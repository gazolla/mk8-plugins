///usr/bin/env jbang "$0" "$@" ; exit $?
//JAVA 26+
//DEPS com.fasterxml.jackson.core:jackson-databind:2.17.2
//DEPS com.fasterxml.jackson.datatype:jackson-datatype-jsr310:2.17.2
//SOURCES ../../../../kernel/KernelEvent.java
//SOURCES ../../../../kernel/Log.java
//SOURCES ../../../../kernel/interceptors/plugin/PluginConfig.java
//SOURCES ../../../../kernel/interceptors/plugin/PluginBase.java
//SOURCES ../../helpers/PqTls.java
//SOURCES ../../helpers/Channel.java
//SOURCES ../../helpers/SlashCommands.java
//SOURCES ../../helpers/ChatRender.java
//SOURCES ../../helpers/Pairing.java
//SOURCES ../../helpers/Workspace.java
//SOURCES ../../helpers/KernelClient.java
//SOURCES ../../helpers/SecretClient.java
//SOURCES DiscordText.java
//SOURCES DiscordRest.java
//SOURCES DiscordGateway.java

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import java.io.OutputStream;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.file.*;
import java.time.LocalDate;
import java.util.*;
import java.util.concurrent.*;

/**
 * DiscordPlugin — Kiwi on Discord: a channel (helpers/Channel.java contract) over Discord's gateway
 * and REST API, with no library and no public URL.
 *
 * Onboarding, all from the chat:
 *   1. The token lives in the vault (DISCORD_BOT_TOKEN). Without it the plugin waits quietly; the
 *      owner says "conectar o Discord", system.discord.setup answers "not set" with the steps, and
 *      the assistant asks for the token (secret_request). Within seconds the bot is online.
 *   2. setup returns the invite link (with the right permissions and the slash commands) and a
 *      one-time pairing code (6 digits, 30 min, 5 wrong tries cancel it); the owner also gets it as
 *      owner.notify in the channels they already use.
 *   3. The owner sends "/pair 123456" to the bot (DM, or the /pair command): their account is linked
 *      (data/discord.json), an animated welcome card plays, and every other channel is told — a
 *      new device was linked. Nobody else can talk to this Kiwi; strangers get a polite line.
 *
 * The conversation: DMs and mentions in a server channel (or /ask). While a request runs, one
 * status message animates (spinner, the agent's live status, elapsed time) and becomes the answer;
 * the user's message gets 👀 then ✅; the bot's status shows 🧠 while busy. Answers are Markdown
 * (tables aligned in code blocks, long ones split without breaking code). Files and images are sent
 * as attachments; the owner's files, images and voice messages come in (voice is transcribed).
 * Secrets are typed into a Discord modal (🔐 button) — never into the chat. Notices (owner.notify)
 * arrive as colored embeds.
 *
 * Capabilities: system.discord.send {message, sessionId?, title?, color?, imageUrl?, url?, silent?,
 * links?}, system.discord.poll {question, answers, hours?, multiSelect?, sessionId?},
 * system.discord.setup {action?: status|pair|unpair, userId?}.
 */
public class DiscordPlugin {

    static final String KEY = "DISCORD_BOT_TOKEN";
    static final String PREFIX = "dc";
    static final String API = "https://discord.com/api/v10";
    static final long PERMISSIONS = (1L << 6) | (1L << 10) | (1L << 11) | (1L << 13) | (1L << 14) | (1L << 15)
            | (1L << 16) | (1L << 18) | (1L << 31) | (1L << 38);   // reactions, view, send, manage msgs, embeds, files, history, ext. emoji, commands, threads

    // ── Config ────────────────────────────────────────────────────────────────

    static volatile String pluginId = "discord";
    static volatile long spinnerMs = 1500;
    static volatile boolean presenceOn = true, guildMentions = true, readAllMessages = false;
    static volatile String idleStatus = "✨ Kiwi", busyStatus = "🧠 …";
    static volatile long maxUploadBytes = 10L * 1024 * 1024, maxDownloadBytes = 25L * 1024 * 1024;
    static volatile int pairingMinutes = 30;
    static volatile String apiBase = API;
    static volatile JsonNode commandsConfig = KernelEvent.MAPPER.createArrayNode();

    // ── Runtime ───────────────────────────────────────────────────────────────

    static volatile OutputStream bus;
    static volatile Channel channel;
    static volatile DiscordRest rest;
    static volatile DiscordGateway gateway;
    static volatile String token, refusedToken;
    static volatile String botId, botName, appId, state = "starting";
    static final Set<String> guilds = ConcurrentHashMap.newKeySet();
    static final long startedAt = System.currentTimeMillis();
    static final Object wake = new Object();

    // ══ State (data/discord.json) ═════════════════════════════════════════════

    static volatile Path statePath = Workspace.PROJECT_ROOT.resolve("data").resolve("discord.json");

    static final class State {
        final Set<String> paired = new LinkedHashSet<>();
        final Map<String, String> dm = new LinkedHashMap<>();       // user id → DM channel id
        String commandsHash = "";
        boolean toldMissingToken = false;
        final Pairing pairing = new Pairing();
    }

    static final State st = new State();

    static synchronized void load() {
        try {
            if (!Files.isRegularFile(statePath)) return;
            JsonNode j = KernelEvent.MAPPER.readTree(Files.readString(statePath));
            j.path("paired").forEach(x -> st.paired.add(x.asText()));
            j.path("dm").fields().forEachRemaining(e -> st.dm.put(e.getKey(), e.getValue().asText()));
            st.commandsHash = j.path("commandsHash").asText("");
            st.toldMissingToken = j.path("toldMissingToken").asBoolean(false);
            st.pairing.code = j.path("pairing").path("code").asText(null);
            st.pairing.expiresAt = j.path("pairing").path("expiresAt").asLong(0);
        } catch (Exception e) {
            log("state unreadable (" + e.getMessage() + "), starting fresh");
        }
    }

    static synchronized void save() {
        try {
            ObjectNode j = KernelEvent.MAPPER.createObjectNode();
            st.paired.forEach(j.putArray("paired")::add);
            ObjectNode dm = j.putObject("dm");
            st.dm.forEach(dm::put);
            j.put("commandsHash", st.commandsHash).put("toldMissingToken", st.toldMissingToken);
            if (st.pairing.code != null) j.putObject("pairing").put("code", st.pairing.code).put("expiresAt", st.pairing.expiresAt);
            Files.createDirectories(statePath.getParent());
            Workspace.writeAtomic(statePath, KernelEvent.MAPPER.writerWithDefaultPrettyPrinter().writeValueAsString(j));
        } catch (Exception e) {
            log("state not saved: " + e.getMessage());
        }
    }


    // ══ Main ═════════════════════════════════════════════════════════════════

    public static void main(String[] args) throws Exception {
        var cfg = PluginConfig.load("plugin.json");
        pluginId = cfg.id();
        configure(cfg.raw().path("config"));
        Log.configure(pluginId.toUpperCase(), null);
        load();
        channel = newChannel();
        PluginBase.run("plugin.json", KernelEvent.DEFAULT_SOCKET, DiscordPlugin::handle, DiscordPlugin::connected);
    }

    static void configure(JsonNode c) {
        spinnerMs = Math.max(1000, c.path("spinnerMs").asLong(spinnerMs));
        presenceOn = c.path("presence").asBoolean(true);
        guildMentions = c.path("guildMentions").asBoolean(true);
        readAllMessages = c.path("readAllMessages").asBoolean(false);
        maxUploadBytes = c.path("maxUploadMB").asLong(10) * 1024 * 1024;
        pairingMinutes = Math.max(5, c.path("pairingMinutes").asInt(30));
        String lang = c.path("language").asText("auto");
        if (lang.equals("pt") || lang.equals("en")) DiscordText.language = lang;
        Channel.pt = "pt".equals(DiscordText.language);
        Channel.texts = c.path("texts");
        commandsConfig = c.path("commands");
        idleStatus = c.path("idleStatus").asText("pt".equals(DiscordText.language) ? "✨ Pronto para ajudar" : "✨ Ready to help");
        busyStatus = c.path("busyStatus").asText("pt".equals(DiscordText.language) ? "🧠 Pensando…" : "🧠 Thinking…");
        apiBase = c.path("apiBase").asText(API);
    }

    static String dashboardUrl() {
        String host = Optional.ofNullable(System.getenv("MK8_DASHBOARD_HOST")).filter(s -> !s.isBlank()).orElse("127.0.0.1");
        String port = Optional.ofNullable(System.getenv("MK8_DASHBOARD_PORT")).filter(s -> !s.isBlank()).orElse("8080");
        return "http://" + host + ":" + port;
    }

    /** The channel with today's allow-list: paired accounts plus DISCORD_ALLOWED_USERS, if set. */
    static Channel newChannel() {
        Set<String> allowed = new LinkedHashSet<>(st.paired);
        String env = System.getenv(Channel.allowListEnv(pluginId));
        String list = env != null && env.strip().equals("*") ? "*" : String.join(",", allowed) + (env == null || env.isBlank() ? "" : "," + env);
        return new Channel(pluginId, PREFIX, list, SURFACE, () -> bus)
                .keepAccessOf(channel)
                .withCommands(new SlashCommands(pluginId, () -> bus, SURFACE::text, DiscordPlugin::dashboardUrl, commandsConfig))
                .privateConversations(c -> c != null && !c.isBlank() && !c.startsWith("c"))
                .restrictFilesTo(Workspace.ROOT, Workspace.AREAS_ROOT)     // a person's area: areas/<area>/
                .renderWith(ChatRender.viaTool(Workspace.ROOT))
                .transcribeWith(ChatRender.transcribeViaTool(Workspace.ROOT))
                .speakWith(ChatRender.speakViaTool(Workspace.ROOT))
                .describeWith(ChatRender.describeViaTool(Workspace.ROOT));       // a photo arrives as text
    }

    static void connected(OutputStream out) {
        bus = out;
        Log.configure(pluginId.toUpperCase(), out);
        Thread.ofVirtual().name("discord-life").start(DiscordPlugin::lifeLoop);
        Thread.ofVirtual().name("discord-presence").start(DiscordPlugin::presenceLoop);
    }

    // ══ Life: wait for the token, validate it, connect, reconnect on a new token ═

    static void lifeLoop() {
        rest = new DiscordRest(apiBase, () -> token);
        while (true) {
            try {
                String t = SecretClient.resolve(KEY);
                if (t == null || t.isBlank()) {
                    state = "waiting-token";
                    if (!st.toldMissingToken && st.paired.isEmpty()) {
                        st.toldMissingToken = true;
                        save();
                        notifyOwner("🎮", "pt".equals(DiscordText.language)
                                ? "Discord instalado. Para ligar, diga \"conectar o Discord\" — eu explico os 3 passos (leva 2 minutos)."
                                : "Discord installed. To turn it on, say \"connect Discord\" — I will walk you through 3 steps (2 minutes).");
                    }
                    pause(30_000);
                    continue;
                }
                t = t.strip();
                if (t.equals(refusedToken)) { state = "token-refused"; pause(60_000); continue; }
                token = t;
                DiscordRest.Resp me = rest.get("/users/@me");
                if (me.status() == 401) {
                    refusedToken = t;
                    state = "token-refused";
                    problem("Discord refused DISCORD_BOT_TOKEN (401): it is wrong or was reset. Developer Portal → your app → Bot → Reset Token, then set DISCORD_BOT_TOKEN again.");
                    continue;
                }
                if (!me.ok()) { state = "offline: " + me.describe(); pause(30_000); continue; }
                botId = me.json().path("id").asText();
                botName = me.json().path("username").asText("Kiwi");
                DiscordRest.Resp app = rest.get("/applications/@me");
                appId = app.ok() ? app.json().path("id").asText(botId) : botId;
                registerCommands();
                DiscordRest.Resp gw = rest.get("/gateway/bot");
                String url = gw.ok() ? gw.json().path("url").asText("wss://gateway.discord.gg") : "wss://gateway.discord.gg";
                int intents = DiscordGateway.DEFAULT_INTENTS | (readAllMessages ? DiscordGateway.MESSAGE_CONTENT : 0);
                gateway = new DiscordGateway(() -> token, intents, LISTENER);
                Thread watcher = Thread.ofVirtual().start(() -> watchToken(gateway));
                gateway.runForever(() -> url);
                watcher.interrupt();
                gateway = null;
                guilds.clear();
            } catch (Exception e) {
                state = "offline: " + e.getMessage();
                log("life loop: " + e.getMessage());
                pause(15_000);
            }
        }
    }

    /** A new token in the vault (the owner reset it) reconnects with it within a minute. */
    static void watchToken(DiscordGateway gw) {
        try {
            while (true) {
                Thread.sleep(60_000);
                String t = SecretClient.resolve(KEY);
                if (t != null && !t.isBlank() && !t.strip().equals(token)) { log("new token in the vault — reconnecting"); gw.stop(); return; }
            }
        } catch (InterruptedException ignored) { }
    }

    static void pause(long ms) {
        synchronized (wake) { try { wake.wait(ms); } catch (InterruptedException ignored) { } }
    }

    static void wakeUp() { synchronized (wake) { wake.notifyAll(); } }

    static final DiscordGateway.Listener LISTENER = new DiscordGateway.Listener() {
        @Override public void dispatch(String type, JsonNode d) {
            switch (type) {
                case "READY" -> {
                    guilds.clear();
                    d.path("guilds").forEach(g -> guilds.add(g.path("id").asText()));
                    state = "connected";
                    log("online as " + botName + " in " + guilds.size() + " server(s)");
                    sendPresence(true);
                    if (st.paired.isEmpty()) announcePairing(false);
                }
                case "RESUMED" -> state = "connected";
                case "GUILD_CREATE" -> guilds.add(d.path("id").asText());
                case "GUILD_DELETE" -> { if (!d.path("unavailable").asBoolean(false)) guilds.remove(d.path("id").asText()); }
                case "MESSAGE_CREATE" -> onMessage(d);
                case "INTERACTION_CREATE" -> onInteraction(d);
                default -> { }
            }
        }
        @Override public void fatal(int code, String reason) {
            state = "stopped: " + reason;
            if (code == 4004) refusedToken = token;
            if (code == 4014 && readAllMessages) {
                readAllMessages = false;
                problem(reason + " Connecting again without it (only DMs and mentions are read).");
                return;
            }
            problem(reason);
        }
        @Override public void state(String s) { if (!s.equals("ready") && !s.equals("resumed")) state = s; }
    };

    // ══ Slash commands ═══════════════════════════════════════════════════════

    static List<Map<String, Object>> commands() {
        List<Map<String, Object>> out = new ArrayList<>(List.of(
            command("ask", "Ask Kiwi anything", "Pergunte qualquer coisa ao Kiwi",
                    List.of(option("text", "texto", "What you want", "O que você quer", true, 4000))),
            command("pair", "Link your Discord account to this Kiwi", "Vincular sua conta do Discord a este Kiwi",
                    List.of(option("code", "codigo", "The 6-digit pairing code", "O código de 6 dígitos", true, 6))),
            command("reset", "Start a new conversation", "Começar uma conversa nova", List.of()),
            command("status", "Kiwi on Discord: connection and account", "Kiwi no Discord: conexão e conta", List.of()),
            command("help", "What I can do here", "O que eu faço aqui", List.of())));
        Set<String> seen = new HashSet<>(Set.of("ask", "pair", "reset", "status", "help"));
        for (SlashCommands.Spec s : SlashCommands.parse(commandsConfig)) {
            String n = s.name().startsWith("/") ? s.name().substring(1) : s.name();
            if (!n.matches("[a-z0-9_-]{1,32}") || !seen.add(n)) continue;
            String dEn = s.desc(false).isBlank() ? n : DiscordText.truncate(s.desc(false), 100);
            String dPt = s.desc(true).isBlank() ? dEn : DiscordText.truncate(s.desc(true), 100);
            List<Map<String, Object>> opts = s.argType() != null && !s.argType().isBlank() && !"dashboard".equals(s.argType())
                    ? List.of(option("arg", "arg", "Optional argument", "Argumento opcional", false, 200))
                    : List.of();
            out.add(command(n, dEn, dPt, opts));
        }
        return out;
    }

    static Map<String, Object> command(String name, String desc, String descPt, List<Map<String, Object>> options) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("name", name);
        m.put("type", 1);
        m.put("description", desc);
        m.put("description_localizations", Map.of("pt-BR", descPt));
        if (!options.isEmpty()) m.put("options", options);
        m.put("contexts", List.of(0, 1));
        m.put("integration_types", List.of(0));
        return m;
    }

    static Map<String, Object> option(String name, String namePt, String desc, String descPt, boolean required, int maxLength) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("type", 3);
        m.put("name", name);
        m.put("name_localizations", Map.of("pt-BR", namePt));
        m.put("description", desc);
        m.put("description_localizations", Map.of("pt-BR", descPt));
        m.put("required", required);
        m.put("max_length", maxLength);
        return m;
    }

    /** Overwrites the global commands, once per command set and application. */
    static void registerCommands() {
        try {
            String hash = Integer.toHexString((appId + KernelEvent.MAPPER.writeValueAsString(commands())).hashCode());
            if (hash.equals(st.commandsHash)) return;
            DiscordRest.Resp r = rest.put("/applications/" + appId + "/commands", commands());
            if (r.ok()) { st.commandsHash = hash; save(); log("slash commands registered"); }
            else log("slash commands not registered: " + r.describe());
        } catch (Exception e) {
            log("slash commands not registered: " + e.getMessage());
        }
    }

    // ══ Onboarding: invite, pairing, welcome card ════════════════════════════

    static String inviteUrl() {
        return "https://discord.com/oauth2/authorize?client_id=" + appId + "&scope=bot%20applications.commands&permissions=" + PERMISSIONS;
    }

    static String ensureCode(boolean fresh) {
        synchronized (st) {
            long now = System.currentTimeMillis();
            if (fresh || !st.pairing.valid(now)) st.pairing.fresh(now, pairingMinutes * 60_000L);
            save();
            return st.pairing.code;
        }
    }

    static String pairingText(String code) {
        boolean pt = "pt".equals(DiscordText.language);
        return (pt ? "Discord conectado como **" + botName + "**. Para vincular a sua conta:\n"
                   + "1. Convide o bot para um servidor seu (pode ser um só seu): " + inviteUrl() + "\n"
                   + "2. Mande para o bot, na DM ou com o comando /pair: `/pair " + code + "` (vale " + pairingMinutes + " min)"
                   : "Discord connected as **" + botName + "**. To link your account:\n"
                   + "1. Invite the bot to a server of yours (one just for you works): " + inviteUrl() + "\n"
                   + "2. Send the bot, in a DM or with the /pair command: `/pair " + code + "` (valid " + pairingMinutes + " min)")
                   + "\n" + Pairing.whose(pt, channel != null && channel.principals != null);
    }

    static void announcePairing(boolean fresh) {
        notifyOwner("🎮", pairingText(ensureCode(fresh)));
    }

    /** "/pair 123456" from anyone: links the account on the right code; 5 wrong tries cancel it. */
    static void pair(String conv, String userId, String userName, String code, Reply reply) {
        Pairing.Result r;
        synchronized (st) { r = st.pairing.check(code, System.currentTimeMillis()); save(); }
        switch (r) {
            case OK -> {
                synchronized (st) { st.paired.add(userId); save(); }
                channel = newChannel();
                channel.announce();
                reply.say(null);
                welcome(conv);
                notifyOwner("🔗", ("pt".equals(DiscordText.language) ? "Discord vinculado à conta **" : "Discord linked to the account **")
                        + userName + "** (" + userId + ").");
            }
            case LOCKED -> { reply.say(DiscordText.phrase("locked")); notifyOwner("⚠️", Channel.say("Discord: 5 wrong pairing codes from ", "Discord: 5 códigos de pareamento errados de ") + userName + " (" + userId + Channel.say("): the code was cancelled.", "): o código foi cancelado.")); }
            default -> reply.say(DiscordText.phrase("badCode"));
        }
    }

    interface Reply { void say(String text); }

    /** The animated welcome card: three steps filling up, then the tips. */
    static void welcome(String conv) {
        try {
            String ch = channelOf(conv);
            String[] steps = {DiscordText.phrase("connecting"), DiscordText.phrase("paired"), DiscordText.phrase("ready")};
            String id = null;
            for (int i = 1; i <= 3; i++) {
                Map<String, Object> embed = new LinkedHashMap<>();
                embed.put("title", "🥝 " + DiscordText.phrase("welcome"));
                embed.put("description", DiscordText.bar(i, 3) + "  " + steps[i - 1] + (i == 3 ? "\n\n" + DiscordText.phrase("tips") : ""));
                embed.put("color", i == 3 ? DiscordText.GREEN : DiscordText.BLURPLE);
                Map<String, Object> body = new LinkedHashMap<>(Map.of("embeds", List.of(embed)));
                if (i == 3) body.put("components", List.of(row(button("reset", "🔄", DiscordText.phrase("newSession").replace("🔄 ", ""), 2),
                                                                button("help", "❔", "Help", 2))));
                if (id == null) id = rest.post("/channels/" + ch + "/messages", body).json().path("id").asText(null);
                else rest.patch("/channels/" + ch + "/messages/" + id, body);
                if (i < 3) Thread.sleep(900);
            }
            if (id != null) react(ch, id, "🎉");
        } catch (Exception e) {
            log("welcome card: " + e.getMessage());
        }
    }

    // ══ Discord → Kiwi ═══════════════════════════════════════════════════════

    record MsgRef(String channelId, String messageId) {}

    static final Map<String, MsgRef> lastUserMessage = new ConcurrentHashMap<>();
    static final Map<String, Long> strangerToldAt = new ConcurrentHashMap<>();
    static final ExecutorService executor = Executors.newVirtualThreadPerTaskExecutor();
    static final Map<String, CompletableFuture<Void>> queues = new ConcurrentHashMap<>();

    /** One conversation's events in order, other conversations at once. */
    static void inOrder(String conv, Runnable task) {
        var mine = new java.util.concurrent.atomic.AtomicReference<CompletableFuture<Void>>();
        queues.compute(conv, (k, prev) -> {
            var next = (prev == null ? CompletableFuture.<Void>completedFuture(null) : prev).thenRunAsync(() -> {
                try { task.run(); } catch (Exception e) { log("conversation " + conv + ": " + e.getMessage()); }
            }, executor);
            mine.set(next);
            return next;
        });
        mine.get().whenComplete((r, e) -> queues.remove(conv, mine.get()));
    }

    /** Where a message belongs: a DM is the author's own conversation; a server channel is "c<id>". */
    static String conversationOf(JsonNode msg) {
        return msg.hasNonNull("guild_id") ? "c" + msg.path("channel_id").asText() : msg.path("author").path("id").asText();
    }

    /** A server message is for us when it mentions the bot or replies to one of its messages. */
    static boolean addressedToBot(JsonNode msg, String botId) {
        if (!msg.hasNonNull("guild_id")) return true;
        for (JsonNode m : msg.path("mentions")) if (botId.equals(m.path("id").asText())) return true;
        return botId.equals(msg.path("referenced_message").path("author").path("id").asText(""));
    }

    static void onMessage(JsonNode d) {
        if (d.path("author").path("bot").asBoolean(false) || botId == null) return;
        boolean dm = !d.hasNonNull("guild_id");
        if (!dm && (!guildMentions || !addressedToBot(d, botId))) return;
        String userId = d.path("author").path("id").asText();
        String conv = conversationOf(d);
        String channelId = d.path("channel_id").asText();
        if (dm && !channelId.equals(st.dm.get(userId))) { synchronized (st) { st.dm.put(userId, channelId); save(); } }
        String text = DiscordText.withoutMention(d.path("content").asText(""), botId);
        MsgRef ref = new MsgRef(channelId, d.path("id").asText());
        inOrder(conv, () -> {
            String code = Pairing.codeIn(text);
            if (code != null) {
                pair(conv, userId, d.path("author").path("username").asText(userId), code,
                        say -> { if (say != null) post(channelId, Map.of("content", say)); });
                return;
            }
            if (!channel.allowed(userId)) {
                if (!dm) return;
                if (channel.join(conv, userId, text)) log("→ invite from " + userId);
                else stranger(channelId, userId);
                return;
            }
            if (text.equalsIgnoreCase("/help")) { help(channelId); return; }
            boolean secret = channel.hasPendingSecret(conv);
            JsonNode atts = d.path("attachments");
            if (!secret && isVoice(d)) {
                JsonNode a = atts.get(0);
                beginRequest(conv, ref);
                channel.voice(conv, userId, "", (int) Math.ceil(a.path("duration_secs").asDouble(0)), () -> download(a, Workspace.ROOT.resolve(ChatRender.VOICE_DIR), conv));
                return;
            }
            if (!secret && atts.size() == 1 && atts.get(0).path("content_type").asText("").startsWith("image/")) {
                JsonNode a = atts.get(0);                                     // one picture: described, like a voice note
                beginRequest(conv, ref);
                channel.photo(conv, userId, text, () -> download(a, Workspace.ROOT.resolve(ChatRender.PHOTO_DIR), conv));
                return;
            }
            String prompt = text;
            if (!secret && atts.size() > 0) {
                List<String> saved = new ArrayList<>();
                for (JsonNode a : atts) {
                    try {
                        Path f = download(a, Workspace.ROOT.resolve("discord").resolve(LocalDate.now().toString()), null);
                        saved.add(Workspace.ROOT.relativize(f).toString().replace('\\', '/'));
                    } catch (Exception e) { log("attachment not saved: " + e.getMessage()); }
                }
                if (!saved.isEmpty()) prompt = (prompt.isBlank() ? "" : prompt + "\n\n") + String.format(DiscordText.phrase("files"), String.join(", ", saved));
            }
            if (prompt.isBlank()) return;
            if (!secret && !prompt.startsWith("/")) beginRequest(conv, ref);
            channel.inbound(conv, userId, prompt, ref);
        });
    }

    static boolean isVoice(JsonNode d) {
        JsonNode a = d.path("attachments").path(0);
        return (d.path("flags").asInt(0) & 8192) != 0 || (d.path("attachments").size() == 1 && a.path("content_type").asText("").startsWith("audio/"));
    }

    /** 👀 on the user's message, and the animated status line starts at once. */
    static void beginRequest(String conv, MsgRef ref) {
        lastUserMessage.put(conv, ref);
        react(ref.channelId(), ref.messageId(), "👀");
        startLive(conv, null);
    }

    static void stranger(String channelId, String userId) {
        log("refused: not let in, " + userId);
        long now = System.currentTimeMillis();
        Long last = strangerToldAt.get(userId);
        if (last != null && now - last < 600_000) return;
        strangerToldAt.put(userId, now);
        String line = Channel.text("stranger", "id", userId);
        if (!line.isBlank()) post(channelId, Map.of("content", line));
    }

    /** Downloads an attachment (Discord's CDN, size-checked) into {@code dir}. */
    static Path download(JsonNode a, Path dir, String conv) throws Exception {
        long size = a.path("size").asLong(0);
        if (size > maxDownloadBytes) throw new IllegalStateException("file of " + size / (1024 * 1024) + " MB (limit " + maxDownloadBytes / (1024 * 1024) + " MB)");
        URI uri = URI.create(a.path("url").asText());
        String host = uri.getHost() == null ? "" : uri.getHost();
        if (!"https".equals(uri.getScheme()) || !(host.endsWith("discordapp.com") || host.endsWith("discordapp.net") || host.endsWith("discord.com")))
            throw new SecurityException("attachment outside Discord's CDN: " + host);
        Files.createDirectories(dir);
        String name = a.path("filename").asText("file").replaceAll("[^A-Za-z0-9._-]", "_").replaceAll("^[._]+", "");
        if (name.isBlank()) name = "file";
        Path f = dir.resolve((conv != null ? conv + "-" : "") + System.currentTimeMillis() % 100000 + "-" + name);
        HttpResponse<Path> r = DOWNLOADS.send(HttpRequest.newBuilder(uri).timeout(java.time.Duration.ofSeconds(60)).GET().build(),
                HttpResponse.BodyHandlers.ofFile(f));
        if (r.statusCode() != 200) { Files.deleteIfExists(f); throw new IllegalStateException("download answered HTTP " + r.statusCode()); }
        if (Files.size(f) > maxDownloadBytes) { Files.deleteIfExists(f); throw new IllegalStateException("file too large"); }
        return f;
    }

    static final HttpClient DOWNLOADS = PqTls.http().connectTimeout(java.time.Duration.ofSeconds(10))
            .followRedirects(HttpClient.Redirect.NEVER).build();

    // ── Interactions: slash commands, buttons, the secret modal ───────────────

    static final Map<String, String[]> pendingSecret = new ConcurrentHashMap<>();   // conversation → {key, prompt}
    static final ThreadLocal<Boolean> quiet = new ThreadLocal<>();

    static String userOf(JsonNode i) {
        JsonNode u = i.path("member").path("user");
        return (u.isMissingNode() ? i.path("user") : u).path("id").asText("");
    }

    static String userNameOf(JsonNode i) {
        JsonNode u = i.path("member").path("user");
        return (u.isMissingNode() ? i.path("user") : u).path("username").asText("");
    }

    static String option(JsonNode i, String name) {
        for (JsonNode o : i.path("data").path("options")) if (name.equals(o.path("name").asText())) return o.path("value").asText("");
        return "";
    }

    /** The text typed in a modal: inside a Label (type 18) or, older form, an action row. */
    static String modalValue(JsonNode i, String customId) {
        for (JsonNode c : i.path("data").path("components")) {
            JsonNode inner = c.path("component");
            if (customId.equals(inner.path("custom_id").asText())) return inner.path("value").asText("");
            for (JsonNode x : c.path("components")) if (customId.equals(x.path("custom_id").asText())) return x.path("value").asText("");
        }
        return "";
    }

    static void onInteraction(JsonNode i) {
        int type = i.path("type").asInt();
        String user = userOf(i);
        String channelId = i.path("channel_id").asText();
        boolean dm = !i.hasNonNull("guild_id");
        String conv = dm ? user : "c" + channelId;
        if (dm && !channelId.isEmpty() && !channelId.equals(st.dm.get(user))) { synchronized (st) { st.dm.put(user, channelId); save(); } }
        String name = type == 2 ? i.path("data").path("name").asText() : i.path("data").path("custom_id").asText();
        executor.execute(() -> {
            try {
                if (type == 2 && name.equals("pair")) {
                    pair(conv, user, userNameOf(i), option(i, "code"), say -> respond(i, 4, ephemeral(say == null ? "✅" : say)));
                    return;
                }
                if (!channel.allowed(user)) { respond(i, 4, ephemeral(DiscordText.phrase("notAllowed"))); return; }
                switch (type == 5 ? "modal:" + name : name) {
                    case "ask" -> {
                        String text = option(i, "text");
                        respond(i, 4, Map.of("content", DiscordText.truncate("💬 " + text, 2000), "allowed_mentions", Map.of("parse", List.of())));
                        inOrder(conv, () -> {
                            startLive(conv, null);
                            channel.inbound(conv, user, text, null);
                        });
                    }
                    case "reset" -> {
                        respond(i, 4, ephemeral(DiscordText.phrase("newSession")));
                        inOrder(conv, () -> { quiet.set(true); try { channel.inbound(conv, user, "/reset", null); } finally { quiet.remove(); } });
                    }
                    case "help" -> respond(i, 4, withFlags(helpBody(), 64));
                    case "status" -> respond(i, 4, withFlags(Map.of("embeds", List.of(statusEmbed())), 64));
                    case "secret" -> {
                        String[] s = pendingSecret.getOrDefault(conv, new String[]{"secret", ""});
                        respond(i, 9, secretModal(s[0], s[1]));
                    }
                    case "modal:secret" -> {
                        String value = modalValue(i, "value");
                        respond(i, 4, ephemeral(Channel.DONE));              // received; the assistant says how it went
                        if (!value.isBlank()) inOrder(conv, () -> { pendingSecret.remove(conv); channel.inbound(conv, user, value, null); });
                    }
                    default -> {
                        if (type == 2) {
                            String arg = option(i, "arg");
                            String line = "/" + name + (arg.isBlank() ? "" : " " + arg.strip());
                            respond(i, 4, ephemeral("⏳ " + line));
                            inOrder(conv, () -> channel.inbound(conv, user, line, null));
                        } else {
                            respond(i, 4, ephemeral("?"));
                        }
                    }
                }
            } catch (Exception e) {
                log("interaction " + name + ": " + e.getMessage());
            }
        });
    }

    static Map<String, Object> secretModal(String key, String prompt) {
        Map<String, Object> input = new LinkedHashMap<>();
        input.put("type", 4);
        input.put("custom_id", "value");
        input.put("style", 1);
        input.put("min_length", 1);
        input.put("max_length", 4000);
        input.put("required", true);
        Map<String, Object> label = new LinkedHashMap<>();
        label.put("type", 18);
        label.put("label", DiscordText.truncate(key, 45));
        if (prompt != null && !prompt.isBlank()) label.put("description", DiscordText.truncate(prompt, 100));
        label.put("component", input);
        return Map.of("custom_id", "secret", "title", DiscordText.truncate(DiscordText.phrase("secretTitle"), 45), "components", List.of(label));
    }

    static Map<String, Object> ephemeral(String text) { return withFlags(Map.of("content", text), 64); }

    static Map<String, Object> withFlags(Map<String, Object> body, int flags) {
        Map<String, Object> m = new LinkedHashMap<>(body);
        m.put("flags", flags);
        return m;
    }

    static void respond(JsonNode i, int type, Map<String, Object> data) {
        try {
            DiscordRest.Resp r = rest.post("/interactions/" + i.path("id").asText() + "/" + i.path("token").asText() + "/callback",
                    Map.of("type", type, "data", data));
            if (!r.ok()) log("interaction answer refused: " + r.describe());
        } catch (Exception e) {
            log("interaction answer failed: " + e.getMessage());
        }
    }

    static Map<String, Object> helpBody() {
        Map<String, Object> embed = new LinkedHashMap<>();
        embed.put("title", "🥝 " + DiscordText.phrase("helpTitle"));
        embed.put("description", DiscordText.phrase("tips"));
        embed.put("color", DiscordText.BLURPLE);
        return Map.of("embeds", List.of(embed), "components", List.of(row(button("reset", "🔄", DiscordText.phrase("newSession").replace("🔄 ", ""), 2))));
    }

    static void help(String channelId) { post(channelId, helpBody()); }

    static Map<String, Object> statusEmbed() {
        Map<String, Object> e = new LinkedHashMap<>();
        e.put("title", "🥝 " + botName);
        long up = (System.currentTimeMillis() - startedAt) / 60_000;
        DiscordGateway g = gateway;
        e.put("description", "**" + state + "**\n" + guilds.size() + " server(s) · " + st.paired.size() + " linked account(s)\n"
                + (g != null && g.latencyMs >= 0 ? "ping " + g.latencyMs + " ms · " : "") + "up " + up + " min");
        e.put("color", state.equals("connected") ? DiscordText.GREEN : DiscordText.ORANGE);
        return e;
    }

    static Map<String, Object> row(Map<String, Object>... buttons) { return Map.of("type", 1, "components", List.of(buttons)); }

    static Map<String, Object> button(String customId, String emoji, String label, int style) {
        Map<String, Object> b = new LinkedHashMap<>();
        b.put("type", 2);
        b.put("style", style);
        b.put("label", DiscordText.truncate(label, 80));
        b.put("custom_id", customId);
        if (emoji != null) b.put("emoji", Map.of("name", emoji));
        return b;
    }

    static Map<String, Object> linkButton(String label, String url) {
        return Map.of("type", 2, "style", 5, "label", DiscordText.truncate(label, 80), "url", url);
    }

    // ══ Kiwi → Discord: the Surface ═══════════════════════════════════════════

    /** The live status message of a request: animated until the answer takes its place. */
    static final class Live {
        final String channelId;
        final long started = System.currentTimeMillis();
        volatile String messageId, status;
        volatile int frame;
        volatile boolean done;
        Live(String channelId, String status) { this.channelId = channelId; this.status = status; }
    }

    static final Map<String, Live> live = new ConcurrentHashMap<>();
    static final long LIVE_MAX_MS = 20 * 60_000;

    static void startLive(String conv, String status) {
        Live existing = live.get(conv);
        if (existing != null) { if (status != null) existing.status = status; return; }
        String ch;
        try { ch = channelOf(conv); } catch (Exception e) { return; }
        Live l = new Live(ch, status);
        if (live.putIfAbsent(conv, l) != null) return;
        Thread.ofVirtual().start(() -> {
            try {
                synchronized (l) {
                    if (l.done) return;
                    l.messageId = rest.post("/channels/" + ch + "/messages", Map.of("content", DiscordText.statusLine(l.status, 0, 0),
                            "flags", 4096, "allowed_mentions", Map.of("parse", List.of()))).json().path("id").asText(null);
                }
                while (true) {
                    Thread.sleep(spinnerMs);
                    if (System.currentTimeMillis() - l.started > LIVE_MAX_MS && live.remove(conv, l)) {
                        synchronized (l) { l.done = true; }
                        deleteMessage(conv, l.messageId);      // an answer that never came: no spinner forever
                        return;
                    }
                    synchronized (l) {
                        if (l.done || l.messageId == null) return;
                        l.frame++;
                        rest.patch("/channels/" + ch + "/messages/" + l.messageId,
                                Map.of("content", DiscordText.statusLine(l.status, System.currentTimeMillis() - l.started, l.frame)));
                    }
                }
            } catch (Exception e) {
                log("status animation: " + e.getMessage());
            }
        });
    }

    /** Ends the animation; the status message id (to turn into the answer), or null. */
    static String stopLive(String conv) {
        Live l = live.remove(conv);
        if (l == null) return null;
        synchronized (l) { l.done = true; return l.messageId; }
    }

    /** Sending options a capability call sets for its own sends (embed, silent, link buttons). */
    record Extra(String title, Integer color, String imageUrl, String url, boolean silent, List<Map<String, Object>> links) {}

    static final ThreadLocal<Extra> extra = new ThreadLocal<>();

    static final Channel.Surface SURFACE = new Channel.Surface() {
        @Override public void text(String c, String text) {
            if (Boolean.TRUE.equals(quiet.get())) return;
            deleteMessage(c, stopLive(c));          // a message instead of an answer ends the animation
            Extra x = extra.get();
            if (x != null) { sendRich(c, text, x); return; }
            if (text.startsWith("🔐 ") && channel != null && channel.hasPendingSecret(c)) {
                sendParts(c, text, Map.of("components", List.of(row(button("secret", "🔐", DiscordText.phrase("secretButton"), 1)))));
                return;
            }
            sendParts(c, text, Map.of());
        }
        @Override public void thinking(String c, String status) { startLive(c, status); Live l = live.get(c); if (l != null) l.status = status; }
        @Override public void typing(String c, String chunk) { startLive(c, null); }
        @Override public void response(String c, String text) {
            String statusMsg = stopLive(c);
            MsgRef user = lastUserMessage.remove(c);
            List<String> ids = sendAnswer(c, text, statusMsg, user);
            if (user != null) {
                unreact(user.channelId(), user.messageId(), "👀");
                react(user.channelId(), user.messageId(), "✅");
            }
            if (!ids.isEmpty() && text.stripLeading().startsWith("🎉")) {
                try { react(channelOf(c), ids.get(0), "🎉"); react(channelOf(c), ids.get(0), "✨"); } catch (Exception ignored) { }
            }
        }
        @Override public void file(String c, Path f) { sendFile(c, f, "📎 **" + f.getFileName() + "**"); }
        @Override public void voice(String c, Path audio) {
            String statusMsg = stopLive(c);
            deleteMessage(c, statusMsg);
            MsgRef user = lastUserMessage.remove(c);
            sendFile(c, audio, "🔊");
            if (user != null) { unreact(user.channelId(), user.messageId(), "👀"); react(user.channelId(), user.messageId(), "✅"); }
        }
        @Override public void redact(String c, Object ref) {
            if (!(ref instanceof MsgRef m)) return;
            try {
                DiscordRest.Resp r = rest.delete("/channels/" + m.channelId() + "/messages/" + m.messageId());
                if (!r.ok()) post(m.channelId(), Map.of("content", DiscordText.phrase("secretDm")));
            } catch (Exception ignored) { }
        }
        // idle: nothing — the answer (or a message in its place) ends the animation.
    };

    /** The answer: the status message becomes its first part (a reply to the user in a server channel). */
    static List<String> sendAnswer(String c, String text, String statusMsg, MsgRef user) {
        List<String> ids = new ArrayList<>();
        try {
            String ch = channelOf(c);
            List<String> parts = DiscordText.split(DiscordText.forDiscord(text), DiscordText.MAX_CONTENT);
            for (int i = 0; i < parts.size(); i++) {
                Map<String, Object> body = new LinkedHashMap<>();
                body.put("content", parts.get(i));
                body.put("allowed_mentions", Map.of("parse", List.of()));
                if (i == 0 && statusMsg != null) {
                    body.put("flags", 0);
                    DiscordRest.Resp r = rest.patch("/channels/" + ch + "/messages/" + statusMsg, body);
                    if (r.ok()) { ids.add(statusMsg); continue; }
                    deleteMessage(c, statusMsg);
                }
                if (i == 0 && user != null && c.startsWith("c"))
                    body.put("message_reference", Map.of("message_id", user.messageId(), "fail_if_not_exists", false));
                DiscordRest.Resp r = rest.post("/channels/" + ch + "/messages", body);
                if (r.ok()) ids.add(r.json().path("id").asText());
                else log("answer part not delivered: " + r.describe());
            }
        } catch (Exception e) {
            log("answer not delivered to " + c + ": " + e.getMessage());
        }
        return ids;
    }

    static void sendParts(String c, String text, Map<String, Object> lastExtras) {
        try {
            String ch = channelOf(c);
            List<String> parts = DiscordText.split(DiscordText.forDiscord(text), DiscordText.MAX_CONTENT);
            for (int i = 0; i < parts.size(); i++) {
                Map<String, Object> body = new LinkedHashMap<>();
                body.put("content", parts.get(i));
                body.put("allowed_mentions", Map.of("parse", List.of()));
                if (i == parts.size() - 1) body.putAll(lastExtras);
                post(ch, body);
            }
        } catch (Exception e) {
            log("message not delivered to " + c + ": " + e.getMessage());
        }
    }

    /** A notice or a capability send with options: an embed (title, color, image) and link buttons. */
    static void sendRich(String c, String text, Extra x) {
        try {
            String ch = channelOf(c);
            Map<String, Object> embed = new LinkedHashMap<>();
            if (x.title() != null) embed.put("title", DiscordText.truncate(x.title(), 256));
            if (x.url() != null) embed.put("url", x.url());
            embed.put("description", DiscordText.truncate(DiscordText.forDiscord(text), 4096));
            embed.put("color", x.color() != null ? x.color() : DiscordText.colorOf(text));
            if (x.imageUrl() != null) embed.put("image", Map.of("url", x.imageUrl()));
            Map<String, Object> body = new LinkedHashMap<>();
            body.put("embeds", List.of(embed));
            if (x.silent()) body.put("flags", 4096);
            if (x.links() != null && !x.links().isEmpty()) body.put("components", List.of(Map.of("type", 1, "components", x.links())));
            DiscordRest.Resp r = rest.post("/channels/" + ch + "/messages", body);
            if (!r.ok()) throw new IllegalStateException(r.describe());
        } catch (Exception e) {
            throw new IllegalStateException("not delivered to " + c + ": " + e.getMessage(), e);
        }
    }

    static void sendFile(String c, Path f, String caption) {
        try {
            String ch = channelOf(c);
            long size = Files.size(f);
            if (size > maxUploadBytes) {
                post(ch, Map.of("content", String.format(DiscordText.phrase("tooBig"), f.getFileName(), size / (1024 * 1024),
                        Workspace.ROOT.relativize(f.toAbsolutePath()).toString().replace('\\', '/'))));
                return;
            }
            DiscordRest.Resp r = rest.upload("POST", "/channels/" + ch + "/messages", Map.of("content", caption,
                    "allowed_mentions", Map.of("parse", List.of())), List.of(f));
            if (!r.ok()) log("file " + f.getFileName() + " not sent: " + r.describe());
        } catch (Exception e) {
            log("file " + f.getFileName() + " not sent: " + e.getMessage());
        }
    }

    static void post(String channelId, Map<String, Object> body) {
        try {
            DiscordRest.Resp r = rest.post("/channels/" + channelId + "/messages", body);
            if (!r.ok()) log("message not delivered to " + channelId + ": " + r.describe());
        } catch (Exception e) {
            log("message not delivered to " + channelId + ": " + e.getMessage());
        }
    }

    static void deleteMessage(String c, String messageId) {
        if (messageId == null) return;
        try { rest.delete("/channels/" + channelOf(c) + "/messages/" + messageId); } catch (Exception ignored) { }
    }

    static void react(String channelId, String messageId, String emoji) {
        if (rest == null) return;
        Thread.ofVirtual().start(() -> {
            try { rest.put("/channels/" + channelId + "/messages/" + messageId + "/reactions/" + DiscordRest.enc(emoji) + "/@me", null); }
            catch (Exception ignored) { }
        });
    }

    static void unreact(String channelId, String messageId, String emoji) {
        try { rest.delete("/channels/" + channelId + "/messages/" + messageId + "/reactions/" + DiscordRest.enc(emoji) + "/@me"); }
        catch (Exception ignored) { }
    }

    /** A conversation's Discord channel: "c<id>" is that channel; a user id is their DM (opened once, remembered). */
    static String channelOf(String conv) throws Exception {
        if (conv.startsWith("c")) return conv.substring(1);
        String known = st.dm.get(conv);
        if (known != null) return known;
        if (rest == null || token == null) throw new IllegalStateException("Discord is not connected");
        DiscordRest.Resp r = rest.post("/users/@me/channels", Map.of("recipient_id", conv));
        if (!r.ok()) throw new IllegalStateException("cannot open a DM with " + conv + ": " + r.describe()
                + (r.code() == 50007 ? " (the user must share a server with the bot and allow DMs)" : ""));
        String id = r.json().path("id").asText();
        synchronized (st) { st.dm.put(conv, id); save(); }
        return id;
    }

    // ── Presence ──────────────────────────────────────────────────────────────

    static volatile String presenceSent = "";

    static void presenceLoop() {
        while (true) {
            try { Thread.sleep(5_000); sendPresence(false); } catch (InterruptedException e) { return; }
        }
    }

    static void sendPresence(boolean force) {
        DiscordGateway g = gateway;
        if (!presenceOn || g == null) return;
        String want = live.isEmpty() ? idleStatus : busyStatus;
        if (!force && want.equals(presenceSent)) return;
        String frame = g.presence(want, "online");
        if (frame != null && g.send(frame)) presenceSent = want;
    }

    // ══ Bus: events and capabilities ═════════════════════════════════════════

    static void handle(String json, OutputStream out) throws Exception {
        bus = out;
        KernelEvent ev = KernelEvent.MAPPER.readValue(json, KernelEvent.class);
        switch (ev.type()) {
            case "plugin.ready" -> {                                 // its accounts, to whoever keeps an access policy
                if (pluginId.equals(KernelEvent.MAPPER.readTree(ev.payload()).path("id").asText(pluginId))) channel.announce();
            }
            case "capability.system.discord.send"  -> answer(ev, out, DiscordPlugin::capSend);
            case "capability.system.discord.poll"  -> answer(ev, out, DiscordPlugin::capPoll);
            case "capability.system.discord.setup" -> answer(ev, out, DiscordPlugin::capSetup);
            case "owner.notify" -> {
                if (token == null) return;
                JsonNode p = KernelEvent.MAPPER.readTree(ev.payload());
                String text = p.path("text").asText(""), icon = p.path("icon").asText("🔔");
                if (text.isBlank()) return;
                String shown = icon.isEmpty() ? text : icon + " " + text;
                for (String c : channel.noticeConversations(p.path("to")))
                    try { sendRich(c, shown, new Extra(null, DiscordText.colorOf(shown), null, null, false, null)); }
                    catch (Exception e) { log(e.getMessage()); }
            }
            case "secret.elicit" -> {
                JsonNode p = KernelEvent.MAPPER.readTree(ev.payload());
                String c = channel.conversation(p.path("sessionId").asText(ev.sessionId()));
                if (c != null) {
                    pendingSecret.put(c, new String[]{p.path("key").asText("secret"), p.path("prompt").asText("")});
                    stopLive(c);
                }
                channel.handle(ev);
            }
            default -> { if (channel != null) channel.handle(ev); }
        }
    }

    interface Cap { Object run(JsonNode input) throws Exception; }

    /** Who asked for the capability being answered: its session and the kernel's "principal" stamp. */
    static final ThreadLocal<String> CALLER = new ThreadLocal<>();
    static final ThreadLocal<JsonNode> STAMP = new ThreadLocal<>();

    static void answer(KernelEvent ev, OutputStream out, Cap cap) {
        String type = "capability.result";
        Object body;
        CALLER.set(ev.sessionId());
        try {
            JsonNode p = KernelEvent.MAPPER.readTree(ev.payload());
            STAMP.set(p.get("principal"));
            body = Map.of("result", cap.run(p.has("input") ? p.get("input") : p));
        } catch (Exception e) {
            type = "capability.error";
            body = Map.of("reason", "discord: " + (e.getMessage() == null ? e.toString() : e.getMessage()));
        } finally {
            CALLER.remove();
            STAMP.remove();
        }
        try {
            PluginBase.publish(KernelEvent.withCorrelation(type, KernelEvent.MAPPER.writeValueAsString(body), pluginId,
                    ev.correlationId(), ev.sessionId()), out);
        } catch (Exception e) {
            log("reply not published: " + e.getMessage());
        }
    }

    static void requireConnected() {
        if (token == null) {
            String t = SecretClient.resolve(KEY);
            if (t == null || t.isBlank()) throw new IllegalStateException(setupGuide());
            wakeUp();
            throw new IllegalStateException("Discord is connecting with the new token — try again in a few seconds");
        }
        if (token.equals(refusedToken)) throw new IllegalStateException("Discord refused DISCORD_BOT_TOKEN: it is wrong or was reset. Ask the owner for the current one (Developer Portal → Bot → Reset Token).");
    }

    static String setupGuide() {
        return KEY + " is not set. Ask the owner for it with the secret elicitation tool. How the owner gets it (2 minutes): "
                + "1) https://discord.com/developers/applications → New Application (any name, e.g. Kiwi); "
                + "2) Bot → Reset Token → copy it (optional: an avatar for the bot); "
                + "3) send it when asked. Then call system.discord.setup again: it returns the invite link and the pairing code.";
    }

    /** system.discord.send: to one conversation or every owner conversation; options make it an embed. */
    static Object capSend(JsonNode in) {
        requireConnected();
        String message = in.path("message").asText("");
        List<Map<String, Object>> links = new ArrayList<>();
        for (JsonNode l : in.path("links")) {
            String u = l.path("url").asText("");
            if (u.startsWith("https://") || u.startsWith("http://")) links.add(linkButton(l.path("label").asText("Open"), u));
            if (links.size() == 5) break;
        }
        boolean rich = in.hasNonNull("title") || in.hasNonNull("color") || in.hasNonNull("imageUrl") || in.hasNonNull("url")
                || in.path("silent").asBoolean(false) || !links.isEmpty();
        Integer color = in.hasNonNull("color") ? parseColor(in.path("color").asText()) : null;
        if (rich) extra.set(new Extra(text(in, "title"), color, text(in, "imageUrl"), text(in, "url"), in.path("silent").asBoolean(false), links));
        try {
            return channel.send(message, in.path("sessionId").asText(null), STAMP.get(), CALLER.get());
        } finally {
            extra.remove();
        }
    }

    static String text(JsonNode in, String f) { String v = in.path(f).asText("").strip(); return v.isEmpty() ? null : v; }

    static Integer parseColor(String s) {
        String v = s.strip().toLowerCase(Locale.ROOT);
        return switch (v) {
            case "green" -> DiscordText.GREEN; case "red" -> DiscordText.RED; case "yellow" -> DiscordText.YELLOW;
            case "orange" -> DiscordText.ORANGE; case "blue" -> DiscordText.BLUE; case "blurple" -> DiscordText.BLURPLE;
            default -> {
                try { yield Integer.parseInt(v.replace("#", ""), 16); }
                catch (Exception e) { throw new IllegalArgumentException("color must be a name (green, red, yellow, orange, blue, blurple) or #RRGGBB"); }
            }
        };
    }

    /** system.discord.poll: a native Discord poll in one conversation (or every owner conversation). */
    static Object capPoll(JsonNode in) throws Exception {
        String question = in.path("question").asText("").strip();
        List<Map<String, Object>> answers = new ArrayList<>();
        for (JsonNode a : in.path("answers")) {
            String t = a.isTextual() ? a.asText() : a.path("text").asText("");
            if (!t.isBlank()) answers.add(Map.of("poll_media", Map.of("text", DiscordText.truncate(t.strip(), 55))));
        }
        if (question.isEmpty()) throw new IllegalArgumentException("'question' is required");
        if (answers.size() < 2 || answers.size() > 10) throw new IllegalArgumentException("a poll needs 2 to 10 answers");
        int hours = Math.max(1, Math.min(768, in.path("hours").asInt(24)));
        requireConnected();
        Map<String, Object> poll = Map.of("question", Map.of("text", DiscordText.truncate(question, 300)), "answers", answers,
                "duration", hours, "allow_multiselect", in.path("multiSelect").asBoolean(false), "layout_type", 1);
        String sid = in.path("sessionId").asText("");
        Collection<String> targets = sid.isBlank() ? channel.ownerConversations() : List.of(Objects.requireNonNull(channel.target(sid),
                "no Discord conversation for " + sid));
        int sent = 0;
        for (String c : targets) {
            DiscordRest.Resp r = rest.post("/channels/" + channelOf(c) + "/messages", Map.of("poll", poll));
            if (!r.ok()) throw new IllegalStateException("poll not created: " + r.describe());
            sent++;
        }
        return "poll sent to " + sent + " conversation(s), open for " + hours + " h";
    }

    /** system.discord.setup: status, invite link and a pairing code; "unpair" removes an account. */
    static Object capSetup(JsonNode in) throws Exception {
        String action = in.path("action").asText("status").strip().toLowerCase(Locale.ROOT);
        boolean mine = !action.equals("pair") || Pairing.forOwner(in.path("forWhom").asText(""));
        requireConnected();
        if (botId == null) for (int i = 0; i < 20 && botId == null; i++) Thread.sleep(500);
        Map<String, Object> r = new LinkedHashMap<>();
        if (action.equals("unpair")) {
            String user = in.path("userId").asText("").strip();
            boolean removed;
            synchronized (st) { removed = st.paired.remove(user); save(); }
            if (!removed) throw new IllegalArgumentException("account " + user + " is not linked (linked: " + st.paired + ")");
            channel = newChannel();
            channel.announce();
            r.put("unpaired", user);
        }
        r.put("state", state);
        r.put("bot", botName);
        r.put("servers", guilds.size());
        r.put("linkedAccounts", new ArrayList<>(st.paired));
        r.put("inviteUrl", appId == null ? null : inviteUrl());
        DiscordGateway g = gateway;
        if (g != null && g.latencyMs >= 0) r.put("pingMs", g.latencyMs);
        if (!mine) {
            r.put("nextStep", Pairing.notForOthers(channel != null && channel.principals != null));
        } else if (action.equals("pair") || st.paired.isEmpty()) {
            String code = ensureCode(action.equals("pair"));
            r.put("pairingCode", code);
            r.put("codeValidMinutes", pairingMinutes);
            r.put("nextStep", "Tell the owner: " + pairingText(code).replace("**", ""));
            if (guilds.isEmpty()) r.put("note", "the bot is in no server yet: the owner must open the invite link first (a DM needs a shared server)");
        } else {
            r.put("nextStep", "Discord is ready: the owner talks to the bot in a DM, by mentioning it in a server channel, or with /ask.");
        }
        return r;
    }

    // ── Log ───────────────────────────────────────────────────────────────────

    static void notifyOwner(String icon, String text) {
        OutputStream out = bus;
        if (out == null) return;
        PluginBase.publishSafe(KernelEvent.of("owner.notify", Channel.json(Map.of("text", text, "icon", icon)), pluginId), out);
    }

    /** A problem only the owner can fix: logged as an error (the kernel reports it) and told once. */
    static final Set<String> told = ConcurrentHashMap.newKeySet();

    static void problem(String msg) {
        if (!told.add(msg)) return;
        Log.error(msg);
    }

    static void log(String msg) { System.out.println("[DISCORD] " + msg); }
}
