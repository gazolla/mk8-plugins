///usr/bin/env jbang "$0" "$@" ; exit $?
//JAVA 26+
//DEPS com.fasterxml.jackson.core:jackson-databind:2.17.2
//DEPS com.fasterxml.jackson.datatype:jackson-datatype-jsr310:2.17.2
//DEPS com.github.pengrad:java-telegram-bot-api:8.3.0
//SOURCES ../../../../kernel/KernelEvent.java
//SOURCES ../../../../kernel/Log.java
//SOURCES ../../../../kernel/interceptors/plugin/PluginConfig.java
//SOURCES ../../../../kernel/interceptors/plugin/PluginBase.java
//SOURCES ../../helpers/PqTls.java
//SOURCES ../../helpers/Channel.java
//SOURCES ../../helpers/SlashCommands.java
//SOURCES ../../helpers/Workspace.java
//SOURCES ../../helpers/KernelClient.java
//SOURCES ../../helpers/ChatRender.java
//SOURCES ../../helpers/SecretClient.java
//SOURCES ../../helpers/Pairing.java
//SOURCES TelegramRichText.java

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.pengrad.telegrambot.TelegramBot;
import com.pengrad.telegrambot.model.BotCommand;
import com.pengrad.telegrambot.model.LinkPreviewOptions;
import com.pengrad.telegrambot.model.Message;
import com.pengrad.telegrambot.model.Update;
import com.pengrad.telegrambot.model.reaction.ReactionTypeEmoji;
import com.pengrad.telegrambot.model.request.ChatAction;
import com.pengrad.telegrambot.model.request.ParseMode;
import com.pengrad.telegrambot.model.request.ReplyParameters;
import com.pengrad.telegrambot.request.*;
import com.pengrad.telegrambot.response.GetMeResponse;
import com.pengrad.telegrambot.response.GetUpdatesResponse;

import java.io.OutputStream;
import java.nio.file.*;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * TelegramPlugin — Telegram Bot channel for the Kiwi distro (pengrad 8.3.0, long-polling).
 *
 * A channel under the shared contract (helpers/Channel.java): sessions, the allow-list, secret
 * capture, built-in commands, file delivery and owner notifications live there. This class only
 * knows Telegram: polling updates into {@link Channel#inbound}, and the {@link Channel.Surface} —
 * Markdown messages split at 4000 chars, the status message edited into the answer, the typing
 * indicator, photos/documents, deleting a captured secret. Sessions keep the "tg-<chatId>" form.
 *
 * Token: TELEGRAM_BOT_TOKEN — the environment variable (.env) first, else the vault. Without it the
 *        plugin waits quietly; system.telegram.setup tells the assistant how the owner gets one, and
 *        a token stored later (or changed) is picked up within a minute.
 * Access: accounts linked with a one-time pairing code (data/telegram.json; the owner opens
 *        t.me/<bot>?start=<code> or sends /pair <code>), plus TELEGRAM_ALLOWED_USERS — comma-separated
 *        Telegram user IDs (deny-by-default; "*" deliberately opens it to anyone).
 */
public class TelegramPlugin {

    static final String KEY = "TELEGRAM_BOT_TOKEN";
    static volatile String apiUrl = "https://api.telegram.org/bot";   // a fake Telegram in the tests

    static final Map<Long, TypingLoop> typingLoops = new ConcurrentHashMap<>();
    static final Map<Long, Integer>    thinkingMsg = new ConcurrentHashMap<>(); // chatId → status messageId
    static final Map<Long, Integer>    lastUserMsgId = new ConcurrentHashMap<>(); // chatId → latest user messageId

    static final LinkPreviewOptions NO_PREVIEW = new LinkPreviewOptions().isDisabled(true);
    static final LinkPreviewOptions COMPACT_PREVIEW = new LinkPreviewOptions().preferSmallMedia(true);

    static final Map<String, String> EFFECT_IDS = Map.ofEntries(
            Map.entry("confetti", "5104841245755180586"),
            Map.entry("party", "5104841245755180586"),
            Map.entry("🎉", "5104841245755180586"),
            Map.entry("fire", "5046509860389126442"),
            Map.entry("🔥", "5046509860389126442"),
            Map.entry("heart", "5159385139981059251"),
            Map.entry("❤️", "5159385139981059251"),
            Map.entry("thumbs_up", "5107584321108051014"),
            Map.entry("thumbsup", "5107584321108051014"),
            Map.entry("👍", "5107584321108051014"),
            Map.entry("thumbs_down", "5104858069142078462"),
            Map.entry("👎", "5104858069142078462"),
            Map.entry("poop", "5046589136895476101"),
            Map.entry("💩", "5046589136895476101")
    );

    record SendOptions(String effect, boolean silent, boolean protect, Integer replyToMsgId) {
        static final SendOptions DEFAULT = new SendOptions(null, false, false, null);
    }

    static volatile TelegramBot  bot;
    static volatile String       pluginId = "telegram";
    static volatile OutputStream globalOut;
    static volatile Channel      channel;
    static volatile Map<String, String> customEmojis = Map.of();
    static volatile boolean      effectsEnabled = !"false".equalsIgnoreCase(System.getenv("MK8_TELEGRAM_EFFECTS"));
    static final ThreadLocal<SendOptions> pendingSendOpts = new ThreadLocal<>();
    static final AtomicBoolean   polling = new AtomicBoolean(false);
    static final AtomicBoolean   restartPolling = new AtomicBoolean(false);
    static volatile String       token;                 // the token in use
    static volatile String       refusedToken;          // a token Telegram refused (not retried)
    static volatile String       botUsername;           // without the @
    static volatile String       state = "starting";
    static volatile int          pairingMinutes = 30;
    static volatile boolean      pt = Locale.getDefault().getLanguage().equals("pt");
    static volatile JsonNode     commandsConfig = KernelEvent.MAPPER.createArrayNode();
    static final Object          wake = new Object();

    record TypingLoop(Thread thread, AtomicBoolean cancelled) {
        void stop() { cancelled.set(true); thread.interrupt(); }
    }

    /** How Telegram shows things; conversations are chat ids. */
    static final Channel.Surface SURFACE = new Channel.Surface() {
        @Override public void text(String c, String text) {
            SendOptions opts = pendingSendOpts.get();
            sendMessage(Long.parseLong(c), text, opts != null ? opts : SendOptions.DEFAULT);
        }
        @Override public void thinking(String c, String status) {
            long chatId = Long.parseLong(c);
            stopTypingLoop(chatId);
            String html = toThinkingHtml(status);
            Integer msgId = thinkingMsg.get(chatId);       // one status line per request: edit it in place
            if (msgId != null) {
                var edit = bot.execute(new EditMessageText(chatId, msgId, html)
                        .parseMode(ParseMode.HTML)
                        .linkPreviewOptions(NO_PREVIEW));
                if (edit.isOk() || String.valueOf(edit.description()).contains("not modified")) return;
                var plainEdit = bot.execute(new EditMessageText(chatId, msgId, status));
                if (plainEdit.isOk() || String.valueOf(plainEdit.description()).contains("not modified")) return;
            }
            var resp = bot.execute(new SendMessage(chatId, html)
                    .parseMode(ParseMode.HTML)
                    .linkPreviewOptions(NO_PREVIEW)
                    .disableNotification(true));
            if (!resp.isOk()) resp = bot.execute(new SendMessage(chatId, status).disableNotification(true));
            if (resp.isOk()) thinkingMsg.put(chatId, resp.message().messageId());
        }
        @Override public void response(String c, String text) {
            long chatId = Long.parseLong(c);
            Integer userMsgId = lastUserMsgId.remove(chatId);
            Integer msgId = thinkingMsg.remove(chatId);
            String effectId = inferEffectId(text, chatId);
            SendOptions opts = new SendOptions(effectId, false, false, chatId < 0 ? userMsgId : null);

            if (msgId != null && effectId != null) {
                // Message effects only play on SendMessage (EditMessageText cannot attach messageEffectId).
                try { bot.execute(new DeleteMessage(chatId, msgId)); } catch (Exception ignored) {}
                sendMessage(chatId, text, opts);
            } else if (msgId != null) {
                editThinkingIntoResponse(chatId, msgId, text, opts);
            } else {
                sendMessage(chatId, text, opts);
            }
            if (userMsgId != null) reactAsync(chatId, userMsgId, "👍");
        }
        @Override public void typing(String c, String chunk) {
            long chatId = Long.parseLong(c);
            if (!thinkingMsg.containsKey(chatId)) startTypingLoop(chatId);
        }
        @Override public void file(String c, Path f) { sendFile(Long.parseLong(c), f); }
        @Override public void voice(String c, Path audio) {
            long chatId = Long.parseLong(c);
            Integer userMsgId = lastUserMsgId.remove(chatId);
            Integer msgId = thinkingMsg.remove(chatId);
            if (msgId != null) {
                try { bot.execute(new DeleteMessage(chatId, msgId)); } catch (Exception ignored) {}
            }
            try { bot.execute(new SendChatAction(chatId, ChatAction.upload_voice)); } catch (Exception ignored) {}
            var resp = bot.execute(new SendVoice(chatId, audio.toFile()));
            if (resp.isOk()) log("sendVoice OK: " + audio.getFileName());
            else { log("sendVoice failed (" + resp.errorCode() + " " + resp.description() + "), sending as a file"); sendFile(chatId, audio); }
            if (userMsgId != null) reactAsync(chatId, userMsgId, "👍");
        }
        @Override public void redact(String c, Object ref) {
            if (ref instanceof Integer id) try { bot.execute(new DeleteMessage(Long.parseLong(c), id)); } catch (Exception ignored) {}
        }
        @Override public void idle(String c) { stopTypingLoop(Long.parseLong(c)); }
        @Override public void notice(String c, String text, String ack) {          // a recado: answered with a button
            var r = bot.execute(new SendMessage(Long.parseLong(c), text).replyMarkup(
                    new com.pengrad.telegrambot.model.request.InlineKeyboardMarkup(
                            new com.pengrad.telegrambot.model.request.InlineKeyboardButton("👍 Visto").callbackData(ACK + ack))));
            if (!r.isOk()) text(c, text + "\n👍 /visto " + ack);
        }
    };

    // ── Main ──────────────────────────────────────────────────────────────────

    public static void main(String[] args) throws Exception {
        PqTls.enable();
        var cfg = PluginConfig.load("plugin.json");
        pluginId = cfg.id();
        loadVisualConfig(cfg.raw());
        configure(cfg.raw().path("config"));
        Log.configure(pluginId.toUpperCase(), null);               // stdout until connected (then also the bus)
        load();
        channel = newChannel();
        // Connected even without a token: the plugin waits for one (from .env or the vault) and
        // system.telegram.setup guides the owner — the boot watch never sees it die.
        PluginBase.run("plugin.json", KernelEvent.DEFAULT_SOCKET, TelegramPlugin::handle, TelegramPlugin::connected);
    }

    static void configure(JsonNode c) {
        pairingMinutes = Math.max(5, c.path("pairingMinutes").asInt(30));
        String lang = c.path("language").asText("auto");
        if (lang.equals("pt") || lang.equals("en")) pt = lang.equals("pt");
        Channel.pt = pt;
        Channel.texts = c.path("texts");
        commandsConfig = c.path("commands");
        if (c.has("maxDownloadMb")) {
            int mb = c.path("maxDownloadMb").asInt(-1);
            if (mb <= 0) throw new IllegalArgumentException("config.maxDownloadMb must be > 0");
            maxDownloadBytes = Math.min(mb, 20) * 1024L * 1024L;
        } else {
            maxDownloadBytes = MAX_DOWNLOAD;
        }
        if (c.has("blockedExtensions") && c.path("blockedExtensions").isArray()) {
            Set<String> blocked = new LinkedHashSet<>(ALWAYS_BLOCKED_EXTENSIONS);
            c.path("blockedExtensions").forEach(n -> {
                String ext = n.asText("").strip().toLowerCase(Locale.ROOT);
                if (!ext.isEmpty()) blocked.add(ext.startsWith(".") ? ext : "." + ext);
            });
            blockedExtensions = Set.copyOf(blocked);
        } else {
            blockedExtensions = DEFAULT_BLOCKED_EXTENSIONS;
        }
    }

    static String dashboardUrl() {
        String host = Optional.ofNullable(System.getenv("MK8_DASHBOARD_HOST")).filter(s -> !s.isBlank()).orElse("127.0.0.1");
        String port = Optional.ofNullable(System.getenv("MK8_DASHBOARD_PORT")).filter(s -> !s.isBlank()).orElse("8080");
        return "http://" + host + ":" + port;
    }

    /** The channel with today's allow-list: linked accounts plus TELEGRAM_ALLOWED_USERS, if set. */
    static Channel newChannel() {
        String env = System.getenv(Channel.allowListEnv(pluginId));
        String list = env != null && env.strip().equals("*") ? "*"
                : String.join(",", st.paired) + (env == null || env.isBlank() ? "" : "," + env);
        return new Channel(pluginId, "tg", list, SURFACE, () -> globalOut)
                .keepAccessOf(channel)
                .withCommands(new SlashCommands(pluginId, () -> globalOut, SURFACE::text, TelegramPlugin::dashboardUrl, commandsConfig))
                .restrictFilesTo(Workspace.ROOT, Workspace.AREAS_ROOT)     // a person's area: areas/<area>/
                .renderWith(ChatRender.viaTool(Workspace.ROOT))    // a chart, diagram or report arrives as PNG/PDF
                .transcribeWith(ChatRender.transcribeViaTool(Workspace.ROOT))    // a voice message arrives as text
                .speakWith(ChatRender.speakViaTool(Workspace.ROOT))              // and is answered by voice too
                .describeWith(ChatRender.describeViaTool(Workspace.ROOT));       // a photo arrives as text
    }

    /** Nobody may talk to this bot yet: no linked account and no TELEGRAM_ALLOWED_USERS. */
    static boolean nobodyAllowed() {
        String env = System.getenv(Channel.allowListEnv(pluginId));
        return st.paired.isEmpty() && (env == null || env.isBlank());
    }

    /** The token: the vault, else the environment (.env) — Secrets; null when neither has it. */
    static String currentToken() {
        return SecretClient.resolve(KEY);
    }

    static TelegramBot newBot(String t) {
        // OkHttp read timeout must exceed the long-poll timeout (30 s)
        var okHttp = new okhttp3.OkHttpClient.Builder()
                .connectTimeout(10, TimeUnit.SECONDS)
                .readTimeout(35, TimeUnit.SECONDS)
                .writeTimeout(60, TimeUnit.SECONDS)
                .build();
        return new TelegramBot.Builder(t).okHttpClient(okHttp).apiUrl(apiUrl).build();
    }

    // ── Life: wait for a token, check it, poll; a new token restarts the polling ──

    static void lifeLoop() {
        while (true) {
            try {
                String t = currentToken();
                if (t == null) {
                    state = "waiting-token";
                    if (!st.toldMissingToken && nobodyAllowed()) {
                        st.toldMissingToken = true;
                        save();
                        notifyOwner("✈️", pt ? "Telegram instalado. Para ligar, diga \"conectar o Telegram\" — eu explico os passos (leva 1 minuto)."
                                             : "Telegram installed. To turn it on, say \"connect Telegram\" — I will walk you through it (1 minute).");
                    }
                    pause(30_000);
                    continue;
                }
                if (t.equals(refusedToken)) { state = "token-refused"; pause(60_000); continue; }
                token = t;
                bot = newBot(t);
                if (!tokenAccepted()) {
                    refusedToken = t;
                    bot = null;
                    state = "token-refused";
                    continue;
                }
                state = "connected";
                if (nobodyAllowed()) announcePairing(false);
                restartPolling.set(false);
                Thread watcher = Thread.ofVirtual().start(TelegramPlugin::watchToken);
                pollLoop(globalOut);
                watcher.interrupt();
                if (!restartPolling.get() && refusedToken == null) refusedToken = token;   // a fatal poll error
                bot = null;
            } catch (Exception e) {
                state = "offline: " + e.getMessage();
                log("life loop: " + e.getMessage());
                pause(15_000);
            }
        }
    }

    /** A new token (the owner changed it in the vault or .env) restarts the polling within a minute. */
    static void watchToken() {
        try {
            while (true) {
                Thread.sleep(60_000);
                String t = currentToken();
                if (t != null && !t.equals(token)) {
                    log("new token — reconnecting");
                    refusedToken = null;
                    restartPolling.set(true);
                    return;
                }
            }
        } catch (InterruptedException ignored) { }
    }

    static void pause(long ms) {
        synchronized (wake) { try { wake.wait(ms); } catch (InterruptedException ignored) { } }
    }

    static void wakeUp() { synchronized (wake) { wake.notifyAll(); } }

    /** getMe: false only when Telegram refuses the token (401/404); a network error is left to the poll loop. */
    static boolean tokenAccepted() {
        try {
            GetMeResponse me = bot.execute(new GetMe());
            if (me.isOk()) {
                botUsername = me.user().username();
                log("Bot @" + botUsername + " accepted the token.");
                registerCommandsAsync();
                return true;
            }
            if (fatal(me.errorCode())) { error(refusal(me.errorCode(), me.description())); return false; }
            error("getMe: " + me.errorCode() + " " + me.description());
        } catch (Exception e) {
            error("could not reach Telegram (" + e.getMessage() + ") — will keep trying");
        }
        return true;
    }

    /** 401 Unauthorized / 404 Not Found: the token itself is wrong. */
    static boolean fatal(int code) { return code == 401 || code == 404; }

    static String refusal(int code, String description) {
        return switch (code) {
            case 401, 404 -> "Telegram refused TELEGRAM_BOT_TOKEN (" + code + " " + description + "): the token is wrong or was "
                    + "revoked. Get the current one from @BotFather (/token) and set TELEGRAM_BOT_TOKEN again.";
            case 409 -> "Telegram says another program is reading this bot (409 " + description + "): another Kiwi, "
                    + "or a webhook. Stop it (jbang mk8 stop, or deleteWebhook) — messages will not arrive until then.";
            default  -> "Telegram refused the request (" + code + " " + description + ")";
        };
    }

    // ── Kernel → handler (PluginBase auto-handles capability.bid.request) ──────

    static void handle(String json, OutputStream out) throws Exception {
        globalOut = out;
        KernelEvent ev = KernelEvent.MAPPER.readValue(json, KernelEvent.class);
        switch (ev.type()) {
            case "plugin.ready" -> {
                if (!pluginId.equals(input(ev).path("id").asText(pluginId))) return;
                channel.announce();                                  // its accounts, to whoever keeps an access policy
                if (polling.compareAndSet(false, true)) {
                    log("Connected.");
                    Thread.ofVirtual().name("telegram-life").start(TelegramPlugin::lifeLoop);
                }
            }
            case "capability.system.telegram.send" -> Thread.ofVirtual().start(() -> handleTelegramSend(ev, out));
            case "capability.system.telegram.setup" -> Thread.ofVirtual().start(() -> reply(ev, out, () -> capSetup(input(ev))));
            case "access.policy" -> channel.handle(ev);              // kept even before there is a bot
            default -> { if (bot != null) channel.handle(ev); }      // nothing reaches Telegram without a bot
        }
    }

    // ── Long-poll loop (Telegram → kernel) ────────────────────────────────────

    static final int TRANSIENT_POLL_ERRORS_BEFORE_ALERT = 3;

    /**
     * Escalates a non-fatal polling failure to ERROR (which wakes Triage) only after
     * {@link #TRANSIENT_POLL_ERRORS_BEFORE_ALERT} consecutive failed polls, so an isolated
     * 502/timeout recovers quietly on the next 3 s retry.
     */
    static boolean shouldAlertPollError(int consecutiveProblems, String problem, String lastProblem) {
        if (consecutiveProblems == TRANSIENT_POLL_ERRORS_BEFORE_ALERT) return true;
        return consecutiveProblems > TRANSIENT_POLL_ERRORS_BEFORE_ALERT && !problem.equals(lastProblem);
    }

    static void pollLoop(OutputStream out) {
        var executor = Executors.newVirtualThreadPerTaskExecutor();
        int[] offset = {0};
        String lastProblem = null;                       // log a problem when it starts, not on every retry
        int consecutiveProblems = 0;
        while (!Thread.currentThread().isInterrupted() && !restartPolling.get()) {
            String problem = null;
            try {
                GetUpdatesResponse resp = bot.execute(
                        new GetUpdates().limit(100).offset(offset[0]).timeout(30));
                if (resp.isOk()) {
                    if (resp.updates() != null)
                        for (Update u : resp.updates()) {
                            offset[0] = u.updateId() + 1;
                            final Update upd = u;
                            inOrder(chatOf(upd), () -> handleUpdate(upd), executor);
                        }
                } else {
                    problem = refusal(resp.errorCode(), resp.description());
                    if (fatal(resp.errorCode())) { error(problem + " Polling stopped."); return; }
                }
            } catch (Exception e) {
                if (Thread.currentThread().isInterrupted()) break;
                problem = "poll failed: " + e.getMessage();
            }
            if (problem == null) {
                if (lastProblem != null) log("Polling works again.");
                consecutiveProblems = 0;
            } else {
                consecutiveProblems++;
                if (shouldAlertPollError(consecutiveProblems, problem, lastProblem)) error(problem);
                else if (!problem.equals(lastProblem)) log("Transient poll issue (" + consecutiveProblems + "/" + TRANSIENT_POLL_ERRORS_BEFORE_ALERT + "): " + problem);
                try { Thread.sleep(3_000); } catch (InterruptedException ie) { break; }
            }
            lastProblem = problem;
        }
    }

    /** The open tail of each chat's update queue; removed once the chat goes idle. */
    static final Map<Long, java.util.concurrent.CompletableFuture<Void>> chatQueues = new java.util.concurrent.ConcurrentHashMap<>();

    /**
     * Updates of one chat are handled one after another, in the order Telegram sent them; other
     * chats at once. With a thread per update, two messages sent back to back could reach the bus
     * inverted (docs/concorrencia.md, L2/C3); the agent keeps the order from there on.
     */
    static void inOrder(Long chat, Runnable task, java.util.concurrent.Executor executor) {
        if (chat == null) { executor.execute(task); return; }
        var mine = new java.util.concurrent.atomic.AtomicReference<java.util.concurrent.CompletableFuture<Void>>();
        chatQueues.compute(chat, (k, prev) -> {
            var next = (prev == null ? java.util.concurrent.CompletableFuture.<Void>completedFuture(null) : prev)
                    .thenRunAsync(task, executor);
            mine.set(next);
            return next;
        });
        mine.get().whenComplete((r, e) -> chatQueues.remove(chat, mine.get()));
    }

    static Long chatOf(Update u) {
        return u.message() != null && u.message().chat() != null ? u.message().chat().id() : null;
    }

    /** callback_data of a recado's "Visto" button. */
    static final String ACK = "ack:";

    /** The "Visto" button of a recado: notice.ack, the button removed, the tap answered. */
    static void handleCallback(com.pengrad.telegrambot.model.CallbackQuery q) {
        String data = q.data() == null ? "" : q.data();
        bot.execute(new AnswerCallbackQuery(q.id()).text(data.startsWith(ACK) ? "👍 Visto" : ""));
        if (!data.startsWith(ACK) || q.maybeInaccessibleMessage() == null) return;
        long chatId = q.maybeInaccessibleMessage().chat().id();
        bot.execute(new EditMessageReplyMarkup(chatId, q.maybeInaccessibleMessage().messageId()));
        channel.ack(String.valueOf(chatId), String.valueOf(q.from().id()), data.substring(ACK.length()));
    }

    static void handleUpdate(Update update) {
        try {
            if (update.callbackQuery() != null) { handleCallback(update.callbackQuery()); return; }
            Message msg = update.message();
            if (msg == null) return;
            if (msg.text() == null) {
                if (msg.voice() != null || msg.audio() != null) handleVoice(msg);
                else if (msg.photo() != null && msg.photo().length > 0) handlePhoto(msg);
                else if (msg.document() != null) handleDocument(msg);
                return;
            }
            long chatId = msg.chat().id();
            long userId = msg.from() != null ? msg.from().id() : chatId;
            String text = msg.text().trim();
            boolean privateChat = chatId > 0;                 // groups and channels have negative ids
            String code = Pairing.codeIn(text);
            if (code != null && privateChat) {
                pair(chatId, String.valueOf(userId), nameOf(msg), code);
                return;
            }
            if (!privateChat) {                               // a group: only when Kiwi is called
                text = called(msg, text);
                if (text == null) return;
            }
            if (!channel.allowed(String.valueOf(userId))) {
                if (!privateChat) return;
                if (channel.join(String.valueOf(chatId), String.valueOf(userId), text)) log("→ invite from chatId=" + chatId);
                else stranger(chatId, userId);
                return;
            }
            if (!text.startsWith("/")) {
                lastUserMsgId.put(chatId, msg.messageId());
                reactAsync(chatId, msg.messageId(), "👀");
                startTypingLoop(chatId);
            }
            channel.inbound(String.valueOf(chatId), String.valueOf(userId), text, msg.messageId());
            log("→ inbound chatId=" + chatId);
        } catch (Exception e) {
            log("handleUpdate error: " + e.getMessage());
        }
    }

    /**
     * In a group, what Kiwi was asked — the text without its @mention — or null when it was not
     * called: a command, a message mentioning the bot, or a reply to one of the bot's messages
     * (whatever the bot's privacy mode lets through). "/reset@kiwi_bot" becomes "/reset".
     */
    static String called(Message msg, String text) {
        String me = botUsername;
        String mention = me == null || me.isBlank() ? null : "@" + me;
        if (text.startsWith("/")) {
            if (mention == null) return text;
            String first = text.split("\\s+", 2)[0];
            int at = first.indexOf('@');
            if (at > 0 && !first.substring(at).equalsIgnoreCase(mention)) return null;    // another bot's command
            return at > 0 ? first.substring(0, at) + text.substring(first.length()) : text;
        }
        boolean mentioned = mention != null && text.toLowerCase(java.util.Locale.ROOT).contains(mention.toLowerCase(java.util.Locale.ROOT));
        Message replied = msg.replyToMessage();
        boolean toMe = replied != null && replied.from() != null && Boolean.TRUE.equals(replied.from().isBot())
                && me != null && me.equalsIgnoreCase(replied.from().username());
        if (!mentioned && !toMe) return null;
        String asked = mention == null ? text : text.replaceAll("(?i)" + java.util.regex.Pattern.quote(mention), " ").strip();
        return asked.isEmpty() ? "?" : asked.replaceAll("\\s{2,}", " ");
    }

    /** Bots download files of at most 20 MB (getFile). */
    static final long MAX_DOWNLOAD = 20L * 1024 * 1024;
    static final Set<String> ALWAYS_BLOCKED_EXTENSIONS = Set.of(".key", ".pem", ".db", ".sqlite");
    static final Set<String> DEFAULT_BLOCKED_EXTENSIONS = Set.of(
            ".key", ".pem", ".db", ".sqlite", ".exe", ".bat", ".cmd", ".ps1", ".sh", ".dll", ".msi");
    static volatile long maxDownloadBytes = MAX_DOWNLOAD;
    static volatile Set<String> blockedExtensions = DEFAULT_BLOCKED_EXTENSIONS;

    /** Fails closed on blocked/secret filenames or files exceeding {@link #maxDownloadBytes}. */
    static void validateDocument(String fileName, Long fileSize) {
        String raw = fileName == null ? "" : fileName.replace('\\', '/');
        int slash = raw.lastIndexOf('/');
        String base = (slash >= 0 ? raw.substring(slash + 1) : raw).strip().toLowerCase(Locale.ROOT);
        if (base.equals(".env") || base.startsWith(".env.")) {
            throw new SecurityException(Channel.say("file type not allowed: ", "tipo de arquivo não permitido: ") + base);
        }
        for (String ext : blockedExtensions) {
            if (base.endsWith(ext)) {
                throw new SecurityException(Channel.say("file type not allowed: ", "tipo de arquivo não permitido: ") + ext);
            }
        }
        long limit = maxDownloadBytes;
        if (fileSize != null && fileSize > limit) {
            long mb = Math.max(1, fileSize / (1024 * 1024));
            long limMb = Math.max(1, limit / (1024 * 1024));
            throw new IllegalStateException(Channel.say("a file of " + mb + " MB; limit is " + limMb + " MB",
                    "arquivo de " + mb + " MB; o limite é " + limMb + " MB"));
        }
    }

    /**
     * A voice note or an audio file: the channel transcribes it (helpers/Channel.java, Voice) and it
     * goes on as if typed. The audio is downloaded only for an allowed user, under .chat/voice/.
     */
    static void handleVoice(Message msg) {
        long chatId = msg.chat().id();
        long userId = msg.from() != null ? msg.from().id() : chatId;
        String fileId   = msg.voice() != null ? msg.voice().fileId()   : msg.audio().fileId();
        Integer seconds = msg.voice() != null ? msg.voice().duration() : msg.audio().duration();
        Long size       = msg.voice() != null ? msg.voice().fileSize() : msg.audio().fileSize();
        if (chatId < 0 && called(msg, "") == null) return;   // a group: a voice note only as a reply to Kiwi
        boolean allowed = channel.allowed(String.valueOf(userId));
        if (!allowed) {                                   // the same answer as for typed text
            if (chatId > 0) stranger(chatId, userId);
            return;
        }
        {
            lastUserMsgId.put(chatId, msg.messageId());
            reactAsync(chatId, msg.messageId(), "👀");
            startTypingLoop(chatId);
        }
        // The language of the user's Telegram app ("pt-br"): what the transcription and the spoken answer use.
        String language = msg.from() != null && msg.from().languageCode() != null ? msg.from().languageCode() : "";
        channel.voice(String.valueOf(chatId), String.valueOf(userId), language, seconds == null ? 0 : seconds, () -> {
            if (size != null && size > MAX_DOWNLOAD)
                throw new IllegalStateException(Channel.say("a file of ", "arquivo de ") + size / (1024 * 1024) + Channel.say(" MB; Telegram only delivers up to 20 MB to bots", " MB; o Telegram só entrega até 20 MB a bots"));
            var got = bot.execute(new GetFile(fileId));
            if (!got.isOk() || got.file() == null) throw new IllegalStateException(Channel.say("Telegram did not deliver the file: ", "o Telegram não entregou o arquivo: ") + got.description());
            String path = String.valueOf(got.file().filePath());
            String ext = path.contains(".") ? path.substring(path.lastIndexOf('.') + 1).toLowerCase(Locale.ROOT) : "ogg";
            Path dir = Workspace.ROOT.resolve(ChatRender.VOICE_DIR);
            Files.createDirectories(dir);
            Path f = dir.resolve(chatId + "-" + msg.messageId() + "." + ext);
            Files.write(f, bot.getFileContent(got.file()));
            return f;
        });
        log("→ voice chatId=" + chatId + " " + seconds + " s");
    }

    /**
     * A photo (with its caption): the channel describes it (Channel.photo) and it goes on as text.
     * The largest size is downloaded only for an allowed user, under .chat/photos/. In a group,
     * only when Kiwi is called (a mention in the caption or a reply to it).
     */
    static void handlePhoto(Message msg) {
        long chatId = msg.chat().id();
        long userId = msg.from() != null ? msg.from().id() : chatId;
        String caption = msg.caption() == null ? "" : msg.caption().strip();
        if (chatId < 0) {
            caption = called(msg, caption);
            if (caption == null) return;
            if (caption.equals("?")) caption = "";
        }
        if (!channel.allowed(String.valueOf(userId))) {
            if (chatId > 0) stranger(chatId, userId);
            return;
        }
        lastUserMsgId.put(chatId, msg.messageId());
        reactAsync(chatId, msg.messageId(), "👀");
        startTypingLoop(chatId);
        var biggest = java.util.Arrays.stream(msg.photo())
                .max(java.util.Comparator.comparingLong(p -> p.fileSize() == null ? (long) p.width() * p.height() : p.fileSize())).get();
        channel.photo(String.valueOf(chatId), String.valueOf(userId), caption, () -> {
            if (biggest.fileSize() != null && biggest.fileSize() > MAX_DOWNLOAD)
                throw new IllegalStateException(Channel.say("a photo of ", "foto de ") + biggest.fileSize() / (1024 * 1024) + Channel.say(" MB; Telegram only delivers up to 20 MB to bots", " MB; o Telegram só entrega até 20 MB a bots"));
            var got = bot.execute(new GetFile(biggest.fileId()));
            if (!got.isOk() || got.file() == null) throw new IllegalStateException(Channel.say("Telegram did not deliver the photo: ", "o Telegram não entregou a foto: ") + got.description());
            Path dir = Workspace.ROOT.resolve(ChatRender.PHOTO_DIR);
            Files.createDirectories(dir);
            Path f = dir.resolve(chatId + "-" + msg.messageId() + ".jpg");
            Files.write(f, bot.getFileContent(got.file()));
            return f;
        });
        log("→ photo chatId=" + chatId);
    }

    /**
     * A document/file (PDF, TXT, MD, CSV, ICS, uncompressed image, etc.): downloaded into the
     * caller's area (files/telegram/<date>/ or areas/<home>/telegram/<date>/) and sent to the
     * assistant as a relative path; images sent as documents are also described automatically
     * without deleting the saved file (Channel.document).
     */
    static void handleDocument(Message msg) {
        long chatId = msg.chat().id();
        long userId = msg.from() != null ? msg.from().id() : chatId;
        String caption = msg.caption() == null ? "" : msg.caption().strip();
        if (chatId < 0) {
            caption = called(msg, caption);
            if (caption == null) return;
            if (caption.equals("?")) caption = "";
        }
        if (!channel.allowed(String.valueOf(userId))) {
            if (chatId > 0) stranger(chatId, userId);
            return;
        }
        lastUserMsgId.put(chatId, msg.messageId());
        reactAsync(chatId, msg.messageId(), "👀");
        startTypingLoop(chatId);
        var doc = msg.document();
        String safeName = Channel.safeFileName(doc.fileName());
        Path root = channel.uploadRoot(String.valueOf(userId), Workspace.ROOT, Workspace.AREAS_ROOT);
        channel.document(String.valueOf(chatId), String.valueOf(userId), caption, doc.mimeType(), root, () -> {
            validateDocument(doc.fileName(), doc.fileSize());
            validateDocument(safeName, doc.fileSize());
            var got = bot.execute(new GetFile(doc.fileId()));
            if (!got.isOk() || got.file() == null)
                throw new IllegalStateException(Channel.say("Telegram did not deliver the file: ", "o Telegram não entregou o arquivo: ") + got.description());
            byte[] bytes = bot.getFileContent(got.file());
            validateDocument(safeName, (long) bytes.length);
            Path dir = root.resolve("telegram").resolve(java.time.LocalDate.now().toString());
            Files.createDirectories(dir);
            Path f = SafePath.resolveWithin(dir, chatId + "-" + msg.messageId() + "-" + safeName);
            Files.write(f, bytes);
            return f;
        });
        log("→ document chatId=" + chatId + " " + safeName);
    }

    // ── system.telegram.send capability ───────────────────────────────────────

    static void handleTelegramSend(KernelEvent event, OutputStream out) {
        try {
            requireConnected();
            JsonNode input = KernelEvent.MAPPER.readTree(event.payload());
            JsonNode stamp = input.get("principal");                    // who asks (set by the kernel)
            if (input.has("input")) input = input.get("input");
            String effect = resolveEffectId(input.path("effect").asText(""));
            boolean silent = input.path("silent").asBoolean(false);
            boolean protect = input.path("protect").asBoolean(false);
            pendingSendOpts.set(new SendOptions(effect, silent, protect, null));
            String result;
            try {
                result = channel.send(input.path("message").asText(""), input.path("sessionId").asText(null), stamp, event.sessionId());
            } finally {
                pendingSendOpts.remove();
            }
            PluginBase.publish(KernelEvent.withCorrelation("capability.result",
                KernelEvent.MAPPER.writeValueAsString(Map.of("result", result)),
                pluginId, event.correlationId(), event.sessionId()), out);
        } catch (Exception e) {
            PluginBase.publishSafe(KernelEvent.withCorrelation("capability.error",
                Channel.json(Map.of("reason", String.valueOf(e.getMessage()))),
                pluginId, event.correlationId(), event.sessionId()), out);
        }
    }

    // ── Typing indicator ──────────────────────────────────────────────────────

    static void startTypingLoop(long chatId) {
        AtomicBoolean cancelled = new AtomicBoolean(false);
        Thread t = Thread.ofVirtual().unstarted(() -> {
            while (!cancelled.get()) {
                try {
                    bot.execute(new SendChatAction(chatId, ChatAction.typing));
                    Thread.sleep(4_000);
                } catch (InterruptedException e) {
                    break;
                } catch (RuntimeException e) {
                    if (cancelled.get()) break; // OkHttp may wrap interrupt as RuntimeException
                }
            }
        });
        TypingLoop old = typingLoops.put(chatId, new TypingLoop(t, cancelled));
        if (old != null) old.stop();
        t.start();
    }

    static void stopTypingLoop(long chatId) {
        TypingLoop loop = typingLoops.remove(chatId);
        if (loop != null) loop.stop();
    }

    static void sendFile(long chatId, Path file) {
        String fname = file.getFileName().toString();
        String name = fname.toLowerCase(Locale.ROOT);
        boolean tryPhoto = name.endsWith(".jpg") || name.endsWith(".jpeg")
                        || name.endsWith(".png") || name.endsWith(".gif") || name.endsWith(".webp");
        String caption = "📎 <b>" + TelegramRichText.escapeHtml(fname) + "</b>";
        java.io.File f = file.toFile();
        if (tryPhoto) {
            try { bot.execute(new SendChatAction(chatId, ChatAction.upload_photo)); } catch (Exception ignored) {}
            var resp = bot.execute(new SendPhoto(chatId, f).caption(caption).parseMode(ParseMode.HTML));
            if (resp.isOk()) { log("sendFile OK (photo): " + fname); return; }
            log("sendFile photo failed (" + resp.errorCode() + "), falling back to document");
        }
        if (name.endsWith(".mp3") || name.endsWith(".m4a") || name.endsWith(".ogg") || name.endsWith(".oga")) {
            var resp = bot.execute(new SendAudio(chatId, f).caption(caption).parseMode(ParseMode.HTML));
            if (resp.isOk()) { log("sendFile OK (audio): " + fname); return; }
            log("sendFile audio failed (" + resp.errorCode() + "), falling back to document");
        }
        try { bot.execute(new SendChatAction(chatId, ChatAction.upload_document)); } catch (Exception ignored) {}
        var resp = bot.execute(new SendDocument(chatId, f).caption(caption).parseMode(ParseMode.HTML));
        if (resp.isOk()) log("sendFile OK (document): " + fname);
        else log("sendFile FAILED: " + resp.errorCode() + " — " + resp.description());
    }

    // ── Rich Text, Visual Effects & Reactions ─────────────────────────────────

    static void sendMessage(long chatId, String text) {
        sendMessage(chatId, text, SendOptions.DEFAULT);
    }

    static void sendMessage(long chatId, String text, SendOptions opts) {
        if (text == null || text.isBlank()) return;
        String html = TelegramRichText.toHtml(text, customEmojis);
        List<String> htmlChunks = TelegramRichText.splitHtml(html, 3850);
        List<String> plainChunks = splitMessage(text, 4000);
        String effectId = opts.effect() != null ? opts.effect() : inferEffectId(text, chatId);
        sendHtmlChunks(chatId, htmlChunks, plainChunks, opts, effectId, false);
    }

    private static void editThinkingIntoResponse(long chatId, int msgId, String text, SendOptions opts) {
        String html = TelegramRichText.toHtml(text, customEmojis);
        List<String> htmlChunks = TelegramRichText.splitHtml(html, 3850);
        if (!htmlChunks.isEmpty()) {
            var edit = bot.execute(new EditMessageText(chatId, msgId, htmlChunks.get(0))
                    .parseMode(ParseMode.HTML)
                    .linkPreviewOptions(COMPACT_PREVIEW));
            if (edit.isOk() || String.valueOf(edit.description()).contains("not modified")) {
                if (htmlChunks.size() > 1) {
                    List<String> restHtml = htmlChunks.subList(1, htmlChunks.size());
                    sendHtmlChunks(chatId, restHtml, List.of(), opts, null, true);
                }
                return;
            }
        }
        List<String> plainChunks = splitMessage(text, 4000);
        if (!plainChunks.isEmpty() && bot.execute(new EditMessageText(chatId, msgId, plainChunks.get(0))).isOk()) {
            for (int i = 1; i < plainChunks.size(); i++) {
                bot.execute(new SendMessage(chatId, plainChunks.get(i)));
            }
            return;
        }
        sendMessage(chatId, text, opts);
    }

    private static void sendHtmlChunks(long chatId, List<String> htmlChunks, List<String> plainFallback,
                                       SendOptions opts, String firstChunkEffectId, boolean silentFollowUp) {
        for (int i = 0; i < htmlChunks.size(); i++) {
            String chunk = htmlChunks.get(i);
            SendMessage req = new SendMessage(chatId, chunk)
                    .parseMode(ParseMode.HTML)
                    .linkPreviewOptions(looksLikeNotice(chunk) ? NO_PREVIEW : COMPACT_PREVIEW);
            if (opts.silent() || silentFollowUp || i > 0) req.disableNotification(true);
            if (opts.protect()) req.protectContent(true);
            if (i == 0 && opts.replyToMsgId() != null) {
                req.replyParameters(new ReplyParameters(opts.replyToMsgId()).allowSendingWithoutReply(true));
            }
            if (i == 0 && firstChunkEffectId != null && chatId > 0) {
                req.messageEffectId(firstChunkEffectId);
            }

            var resp = bot.execute(req);
            if (!resp.isOk() && i == 0 && firstChunkEffectId != null && chatId > 0) {
                // Retry without effect in case client/API refuses effect id
                req = new SendMessage(chatId, chunk)
                        .parseMode(ParseMode.HTML)
                        .linkPreviewOptions(looksLikeNotice(chunk) ? NO_PREVIEW : COMPACT_PREVIEW);
                if (opts.silent() || silentFollowUp) req.disableNotification(true);
                if (opts.protect()) req.protectContent(true);
                resp = bot.execute(req);
            }
            if (!resp.isOk()) {
                String fallback = i < plainFallback.size() ? plainFallback.get(i) : stripTags(chunk);
                var plainResp = bot.execute(new SendMessage(chatId, fallback));
                if (!plainResp.isOk()) {
                    Log.warn("reply to chat " + chatId + " not delivered: "
                            + plainResp.errorCode() + " " + plainResp.description());
                }
            }
        }
    }

    static String toThinkingHtml(String status) {
        if (status == null || status.isBlank()) return pt ? "⏳ <i>Pensando...</i>" : "⏳ <i>Thinking...</i>";
        String clean = status.strip();
        if (clean.startsWith("⏳")) {
            String rest = clean.substring(clean.offsetByCodePoints(0, 1)).stripLeading();
            return rest.isEmpty() ? "⏳" : "⏳ <i>" + TelegramRichText.escapeHtml(rest) + "</i>";
        }
        return TelegramRichText.toHtml(clean, customEmojis);
    }

    static boolean looksLikeNotice(String htmlChunk) {
        return htmlChunk.startsWith("⚠️") || htmlChunk.startsWith("🔔")
                || htmlChunk.startsWith("🔐") || htmlChunk.startsWith("✅");
    }

    static String resolveEffectId(String raw) {
        if (raw == null || raw.isBlank()) return null;
        String key = raw.strip().toLowerCase(Locale.ROOT);
        if (EFFECT_IDS.containsKey(key)) return EFFECT_IDS.get(key);
        return key.matches("\\d{5,30}") ? key : null;
    }

    static String inferEffectId(String text, long chatId) {
        if (!effectsEnabled || chatId <= 0 || text == null || text.isBlank()) return null;
        String trimmed = text.stripLeading();
        if (trimmed.startsWith("🎉")) return EFFECT_IDS.get("confetti");
        if (trimmed.startsWith("🔥")) return EFFECT_IDS.get("fire");
        if (trimmed.startsWith("❤️")) return EFFECT_IDS.get("heart");
        if (trimmed.startsWith("✅")) return EFFECT_IDS.get("thumbs_up");
        return null;
    }

    static void reactAsync(long chatId, int messageId, String emoji) {
        if (bot == null || messageId <= 0 || emoji == null || emoji.isBlank()) return;
        Thread.ofVirtual().start(() -> {
            try {
                bot.execute(new SetMessageReaction(chatId, messageId, new ReactionTypeEmoji(emoji)));
            } catch (Exception ignored) {}
        });
    }

    static void registerCommandsAsync() {
        if (bot == null) return;
        Thread.ofVirtual().start(() -> {
            try {
                List<BotCommand> list = new ArrayList<>(List.of(
                        new BotCommand("help", Channel.say("Show help and the available commands", "Mostrar ajuda e comandos disponíveis")),
                        new BotCommand("reset", Channel.say("Start a new, clean session", "Iniciar uma nova sessão limpa")),
                        new BotCommand("cancel", Channel.say("Cancel the current action or capture", "Cancelar ação ou captura atual")),
                        new BotCommand("pair", Channel.say("Link your account with Kiwi's code", "Vincular sua conta com o código do Kiwi"))
                ));
                Set<String> seen = new HashSet<>(Set.of("help", "reset", "cancel", "pair"));
                for (SlashCommands.Spec s : SlashCommands.parse(commandsConfig)) {
                    String name = s.name().startsWith("/") ? s.name().substring(1) : s.name();
                    if (name.matches("[a-z0-9_]{1,32}") && seen.add(name)) {
                        String desc = s.desc(Channel.pt);
                        if (desc.isBlank()) desc = name;
                        if (desc.length() > 256) desc = desc.substring(0, 256);
                        list.add(new BotCommand(name, desc));
                    }
                }
                bot.execute(new SetMyCommands(list.toArray(new BotCommand[0])));
            } catch (Exception ignored) {}
        });
    }

    static void loadVisualConfig(JsonNode raw) {
        if (raw == null) return;
        if (raw.has("effectsEnabled")) effectsEnabled = raw.path("effectsEnabled").asBoolean(true);
        JsonNode mapNode = raw.path("customEmojis");
        if (mapNode.isObject() && !mapNode.isEmpty()) {
            Map<String, String> loaded = new LinkedHashMap<>();
            mapNode.fields().forEachRemaining(e -> {
                String id = e.getValue().asText("").strip();
                if (!e.getKey().isBlank() && id.matches("\\d{5,30}")) loaded.put(e.getKey(), id);
            });
            customEmojis = Collections.unmodifiableMap(loaded);
        }
    }

    private static String stripTags(String html) {
        return html.replaceAll("<[^>]+>", "")
                .replace("&lt;", "<").replace("&gt;", ">")
                .replace("&quot;", "\"").replace("&amp;", "&");
    }

    // ── Onboarding: state, pairing, welcome, setup ────────────────────────────

    static volatile Path statePath = Workspace.PROJECT_ROOT.resolve("data").resolve("telegram.json");

    static final class State {
        final Set<String> paired = new LinkedHashSet<>();
        boolean toldMissingToken = false;
        final Pairing pairing = new Pairing();
    }

    static final State st = new State();

    static synchronized void load() {
        try {
            if (!Files.isRegularFile(statePath)) return;
            JsonNode j = KernelEvent.MAPPER.readTree(Files.readString(statePath));
            j.path("paired").forEach(x -> st.paired.add(x.asText()));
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
            j.put("toldMissingToken", st.toldMissingToken);
            if (st.pairing.code != null) j.putObject("pairing").put("code", st.pairing.code).put("expiresAt", st.pairing.expiresAt);
            Files.createDirectories(statePath.getParent());
            Workspace.writeAtomic(statePath, KernelEvent.MAPPER.writerWithDefaultPrettyPrinter().writeValueAsString(j));
        } catch (Exception e) {
            log("state not saved: " + e.getMessage());
        }
    }

    static String ensureCode(boolean fresh) {
        synchronized (st) {
            long now = System.currentTimeMillis();
            if (fresh || !st.pairing.valid(now)) st.pairing.fresh(now, pairingMinutes * 60_000L);
            save();
            return st.pairing.code;
        }
    }

    /** Opening this link in Telegram and tapping Start sends "/start <code>": pairing in one tap. */
    static String pairingLink(String code) { return "https://t.me/" + botUsername + "?start=" + code; }

    static String pairingText(String code) {
        return (pt ? "Telegram conectado como **@" + botUsername + "**. Para vincular a sua conta, abra no celular " + pairingLink(code)
                    + " e toque em **Iniciar** — ou mande `/pair " + code + "` para o bot (vale " + pairingMinutes + " min)."
                  : "Telegram connected as **@" + botUsername + "**. To link your account, open " + pairingLink(code)
                    + " on your phone and tap **Start** — or send `/pair " + code + "` to the bot (valid " + pairingMinutes + " min).")
                + "\n" + Pairing.whose(pt, channel != null && channel.principals != null);
    }

    static void announcePairing(boolean fresh) { notifyOwner("✈️", pairingText(ensureCode(fresh))); }

    static String nameOf(Message msg) {
        var u = msg.from();
        if (u == null) return String.valueOf(msg.chat().id());
        return u.username() != null ? "@" + u.username() : (u.firstName() + (u.lastName() != null ? " " + u.lastName() : "")).strip();
    }

    /** "/pair 123456" or the deep link's "/start 123456": links the account; 5 wrong tries cancel the code. */
    static void pair(long chatId, String userId, String name, String code) {
        Pairing.Result r;
        synchronized (st) { r = st.pairing.check(code, System.currentTimeMillis()); save(); }
        switch (r) {
            case OK -> {
                synchronized (st) { st.paired.add(userId); save(); }
                channel = newChannel();
                channel.announce();
                welcome(chatId);
                notifyOwner("🔗", (pt ? "Telegram vinculado à conta **" : "Telegram linked to the account **") + name + "** (" + userId + ").");
            }
            case LOCKED -> {
                plain(chatId, pt ? "🔒 Código cancelado depois de 5 tentativas erradas. Peça um novo ao seu Kiwi."
                                 : "🔒 Code cancelled after 5 wrong tries. Ask your Kiwi for a new one.");
                notifyOwner("⚠️", pt ? "Telegram: 5 códigos de pareamento errados de " + name + " (" + userId + "): o código foi cancelado."
                        : "Telegram: 5 wrong pairing codes from " + name + " (" + userId + "): the code was cancelled.");
            }
            default -> plain(chatId, pt ? "❌ Código inválido ou expirado. Peça um novo ao seu Kiwi." : "❌ Invalid or expired code. Ask your Kiwi for a new one.");
        }
    }

    static final Map<Long, Long> toldStranger = new ConcurrentHashMap<>();

    /** Someone not linked writes to the bot: one polite line, at most every 10 minutes. */
    static void stranger(long chatId, long userId) {
        log("refused: not let in, chatId=" + chatId);
        long now = System.currentTimeMillis();
        Long last = toldStranger.get(chatId);
        if (last != null && now - last < 10 * 60_000) return;
        toldStranger.put(chatId, now);
        plain(chatId, Channel.text("stranger", "id", String.valueOf(userId)));
    }

    /** The animated welcome: one message filling up ▰▱▱ → ▰▰▱ → ▰▰▰, then the tips. */
    static void welcome(long chatId) {
        String[] steps = pt ? new String[]{"Conectando…", "Conta vinculada", "Tudo pronto!"} : new String[]{"Connecting…", "Account linked", "All set!"};
        String tips = pt ? "\n\nFale comigo aqui como num chat: perguntas, tarefas, arquivos, fotos e áudios.\n/reset começa uma conversa nova · /help mostra os comandos."
                         : "\n\nTalk to me here like in any chat: questions, tasks, files, photos and voice notes.\n/reset starts a new conversation · /help shows the commands.";
        try {
            Integer id = null;
            for (int i = 1; i <= 3; i++) {
                String text = "🥝 Kiwi\n" + "▰".repeat(i) + "▱".repeat(3 - i) + "  " + steps[i - 1] + (i == 3 ? tips : "");
                if (id == null) {
                    var r = bot.execute(new SendMessage(chatId, text));
                    if (!r.isOk()) return;
                    id = r.message().messageId();
                } else bot.execute(new EditMessageText(chatId, id, text));
                if (i < 3) Thread.sleep(700);
            }
        } catch (Exception e) {
            log("welcome: " + e.getMessage());
        }
    }

    static void plain(long chatId, String text) {
        if (text.isBlank()) return;
        try {
            var sent = bot.execute(new SendMessage(chatId, text));
            if (!sent.isOk()) log("send to chatId=" + chatId + " refused by Telegram: " + sent.errorCode() + " " + sent.description());
        } catch (Exception e) { log("send: " + e.getMessage()); }
    }

    static void notifyOwner(String icon, String text) {
        OutputStream out = globalOut;
        if (out == null) return;
        PluginBase.publishSafe(KernelEvent.of("owner.notify", Channel.json(Map.of("text", text, "icon", icon)), pluginId), out);
    }

    static String setupGuide() {
        return KEY + " is not set. Ask the owner for it with the secret elicitation tool. How the owner gets it (1 minute): "
                + "1) in Telegram, open https://t.me/BotFather and send /newbot; "
                + "2) choose a name (e.g. Kiwi) and a username ending in 'bot'; "
                + "3) BotFather answers with the token — send it when asked. "
                + "Then call system.telegram.setup again: it returns a link that links the owner's account in one tap.";
    }

    /** The bot is connected, or an error that says what is missing; waits briefly for a just-stored token. */
    static void requireConnected() throws InterruptedException {
        if (bot != null && state.equals("connected")) return;
        String t = currentToken();
        if (t == null) throw new IllegalStateException(setupGuide());
        if (t.equals(refusedToken)) throw new IllegalStateException("Telegram refused " + KEY + ": it is wrong or was revoked. "
                + "Ask the owner for the current one (@BotFather → /token).");
        wakeUp();
        for (int i = 0; i < 30 && !(bot != null && state.equals("connected")); i++) Thread.sleep(500);
        if (bot == null || !state.equals("connected"))
            throw new IllegalStateException("Telegram is connecting (" + state + ") — try again in a few seconds");
    }

    /** system.telegram.setup: status, and a one-tap pairing link while no account is linked; unpair removes one. */
    static Object capSetup(JsonNode in) throws Exception {
        String action = in.path("action").asText("status").strip().toLowerCase(Locale.ROOT);
        boolean mine = !action.equals("pair") || Pairing.forOwner(in.path("forWhom").asText(""));
        requireConnected();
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
        r.put("bot", "@" + botUsername);
        r.put("linkedAccounts", new ArrayList<>(st.paired));
        String env = System.getenv(Channel.allowListEnv(pluginId));
        if (env != null && !env.isBlank()) r.put("allowedByEnvironment", env.strip());
        if (!mine) {
            r.put("nextStep", Pairing.notForOthers(channel != null && channel.principals != null));
        } else if (action.equals("pair") || nobodyAllowed()) {
            String code = ensureCode(action.equals("pair"));
            r.put("pairingLink", pairingLink(code));
            r.put("pairingCode", code);
            r.put("codeValidMinutes", pairingMinutes);
            r.put("nextStep", "Tell the owner: " + pairingText(code).replace("**", "").replace("`", ""));
        } else {
            r.put("nextStep", "Telegram is ready: the owner talks to @" + botUsername + " in a private chat.");
        }
        return r;
    }

    static JsonNode input(KernelEvent ev) {
        try {
            JsonNode p = KernelEvent.MAPPER.readTree(ev.payload());
            return p.has("input") ? p.get("input") : p;
        } catch (Exception e) {
            return KernelEvent.MAPPER.createObjectNode();
        }
    }

    interface Work { Object run() throws Exception; }

    static void reply(KernelEvent ev, OutputStream out, Work work) {
        try {
            Object result = work.run();
            PluginBase.publish(KernelEvent.withCorrelation("capability.result",
                    KernelEvent.MAPPER.writeValueAsString(result instanceof String str ? Map.of("result", str) : result),
                    pluginId, ev.correlationId(), ev.sessionId()), out);
        } catch (Exception e) {
            PluginBase.publishSafe(KernelEvent.withCorrelation("capability.error",
                    Channel.json(Map.of("reason", String.valueOf(e.getMessage()))),
                    pluginId, ev.correlationId(), ev.sessionId()), out);
        }
    }

    // ── Helpers ───────────────────────────────────────────────────────────────

    static List<String> splitMessage(String text, int maxLen) {
        if (text.length() <= maxLen) return List.of(text);
        List<String> chunks = new ArrayList<>();
        while (text.length() > maxLen) {
            int cut = text.lastIndexOf('\n', maxLen);
            if (cut < maxLen / 2) cut = maxLen;
            chunks.add(text.substring(0, cut));
            text = text.substring(cut).stripLeading();
        }
        if (!text.isBlank()) chunks.add(text);
        return chunks;
    }

    static void log(String msg) {
        System.out.println("[" + pluginId.toUpperCase() + "] " + msg);
    }

    static final List<String> beforeConnect = new CopyOnWriteArrayList<>();
    static volatile boolean   onBus;

    /**
     * A problem not resolved here: Log.error, which the kernel reports as system.error — the other
     * channels show it to the owner and the heartbeat hands it to the steward (Boot also shows it
     * at start). Before the connection exists it is kept and reported once connected.
     */
    static void error(String msg) {
        if (onBus) { Log.error(msg); return; }
        System.out.println("[" + pluginId.toUpperCase() + "] ERROR: " + msg);
        beforeConnect.add(msg);
    }

    static void connected(OutputStream out) {
        Log.configure(pluginId.toUpperCase(), out);
        onBus = true;
        beforeConnect.forEach(m -> Log.error(m));
        beforeConnect.clear();
    }
}
