// Part of the Discord channel plugin — no JBang header (included via //SOURCES by DiscordPlugin).
//
// The Discord gateway (v10, JSON) over java.net.http.WebSocket. The protocol itself is a small state
// machine, onFrame(json) → frames to send, so it is tested without a network:
//
//   Hello (op 10)          → remember heartbeat_interval; Identify (op 2), or Resume (op 6) when a
//                            session exists. The first heartbeat waits interval × jitter.
//   Heartbeat (op 1)       → {"op":1,"d":<last seq>}; a beat whose ACK (op 11) never came means a
//                            zombie connection: close (4000) and resume.
//   Dispatch (op 0)        → seq kept; READY stores session_id and resume_gateway_url.
//   Reconnect (op 7)       → close and resume.   Invalid Session (op 9): d=true resume, d=false
//                            identify again after 1–5 s.
//   Close codes 4004 (bad token), 4010–4014 (shard/version/intents) are fatal; 1000/1001 end the
//   session (identify again); anything else resumes. Reconnects back off from 1 s to 60 s.
//   Presence (op 3) is throttled (the gateway allows 120 sends a minute).

import com.fasterxml.jackson.databind.JsonNode;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.WebSocket;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicLong;

final class DiscordGateway {

    static final int GUILDS = 1, GUILD_MESSAGES = 1 << 9, GUILD_MESSAGE_REACTIONS = 1 << 10,
                     DIRECT_MESSAGES = 1 << 12, DIRECT_MESSAGE_REACTIONS = 1 << 13, MESSAGE_CONTENT = 1 << 15;
    static final int DEFAULT_INTENTS = GUILDS | GUILD_MESSAGES | GUILD_MESSAGE_REACTIONS | DIRECT_MESSAGES | DIRECT_MESSAGE_REACTIONS;
    static final long PRESENCE_MIN_GAP_MS = 15_000;

    interface Listener {
        void dispatch(String type, JsonNode data);
        /** Something the owner must fix (bad token, intents): the gateway stops. */
        void fatal(int code, String reason);
        default void state(String state) {}
    }

    /** What the protocol asks the transport to do after a frame. */
    record Actions(List<String> send, boolean reconnect, boolean waitBeforeIdentify) {
        static Actions none() { return new Actions(List.of(), false, false); }
        static Actions send(String... frames) { return new Actions(List.of(frames), false, false); }
    }

    final java.util.function.Supplier<String> token;
    final int intents;
    final Listener listener;

    volatile Long seq = null;
    volatile String sessionId = null, resumeUrl = null;
    volatile long heartbeatInterval = 41_250;
    volatile boolean acked = true;
    volatile long lastBeatSent = 0, latencyMs = -1;
    volatile JsonNode lastPresence = null;
    volatile long lastPresenceSent = 0;

    DiscordGateway(java.util.function.Supplier<String> token, int intents, Listener listener) {
        this.token = token;
        this.intents = intents;
        this.listener = listener;
    }

    // ── Protocol (pure) ───────────────────────────────────────────────────────

    Actions onFrame(String json) throws Exception {
        JsonNode f = KernelEvent.MAPPER.readTree(json);
        int op = f.path("op").asInt(-1);
        switch (op) {
            case 10 -> {
                heartbeatInterval = f.path("d").path("heartbeat_interval").asLong(41_250);
                acked = true;
                hello.countDown();
                return Actions.send(sessionId != null && seq != null ? resume() : identify());
            }
            case 0 -> {
                if (f.hasNonNull("s")) seq = f.get("s").asLong();
                String t = f.path("t").asText("");
                JsonNode d = f.path("d");
                if ("READY".equals(t)) {
                    sessionId = d.path("session_id").asText(null);
                    resumeUrl = d.path("resume_gateway_url").asText(null);
                    listener.state("ready");
                } else if ("RESUMED".equals(t)) listener.state("resumed");
                listener.dispatch(t, d);
                return Actions.none();
            }
            case 1 -> { return Actions.send(heartbeat()); }
            case 11 -> {
                acked = true;
                if (lastBeatSent > 0) latencyMs = System.currentTimeMillis() - lastBeatSent;
                return Actions.none();
            }
            case 7 -> { return new Actions(List.of(), true, false); }
            case 9 -> {
                boolean resumable = f.path("d").asBoolean(false);
                if (!resumable) { sessionId = null; seq = null; resumeUrl = null; }
                return new Actions(List.of(), true, !resumable);
            }
            default -> { return Actions.none(); }
        }
    }

    /** The timer's beat: a heartbeat, or a reconnect when the previous one was never acknowledged. */
    Actions beat() {
        if (!acked) return new Actions(List.of(), true, false);
        acked = false;
        lastBeatSent = System.currentTimeMillis();
        return Actions.send(heartbeat());
    }

    String heartbeat() { Long s = seq; return "{\"op\":1,\"d\":" + (s == null ? "null" : s) + "}"; }

    String identify() {
        Map<String, Object> d = new LinkedHashMap<>();
        d.put("token", token.get());
        d.put("intents", intents);
        d.put("properties", Map.of("os", System.getProperty("os.name", "unknown").toLowerCase(Locale.ROOT), "browser", "kiwi", "device", "kiwi"));
        if (lastPresence != null) d.put("presence", lastPresence);
        return json(frame(2, d));
    }

    String resume() {
        Map<String, Object> d = new LinkedHashMap<>();
        d.put("token", token.get());
        d.put("session_id", sessionId);
        d.put("seq", seq);
        return json(frame(6, d));
    }

    static Map<String, Object> frame(int op, Object d) {
        Map<String, Object> f = new LinkedHashMap<>();
        f.put("op", op);
        f.put("d", d);
        return f;
    }

    /** A custom status ("✨ Ready") — remembered for the next Identify; null when sent too recently. */
    String presence(String state, String status) {
        Map<String, Object> d = new LinkedHashMap<>();
        d.put("since", null);
        d.put("activities", List.of(Map.of("name", "Custom Status", "type", 4, "state", DiscordText.truncate(state, 128))));
        d.put("status", status);
        d.put("afk", false);
        lastPresence = KernelEvent.MAPPER.valueToTree(d);
        long now = System.currentTimeMillis();
        if (now - lastPresenceSent < PRESENCE_MIN_GAP_MS) return null;
        lastPresenceSent = now;
        return json(frame(3, d));
    }

    /** 4004 bad token and 4010–4014 cannot be fixed by reconnecting. */
    static boolean fatal(int code) { return code == 4004 || (code >= 4010 && code <= 4014); }

    /** 1000/1001 (and 4007 invalid seq, 4009 timeout) end the session: identify again. */
    static boolean endsSession(int code) { return code == 1000 || code == 1001 || code == 4007 || code == 4009; }

    static String closeReason(int code) {
        return switch (code) {
            case 4004 -> "Discord refused the bot token (4004): it is wrong or was reset. Copy the current token from the Developer Portal → Bot → Reset Token and set DISCORD_BOT_TOKEN again.";
            case 4013 -> "Discord refused the gateway intents (4013 invalid intents).";
            case 4014 -> "Discord refused a privileged intent (4014): enable 'Message Content Intent' in the Developer Portal → Bot, or set readAllMessages to false.";
            case 4010, 4011 -> "Discord asks for sharding (" + code + "): this bot is in too many servers for one connection.";
            case 4012 -> "Discord refused the API version (4012).";
            default -> "gateway closed with " + code;
        };
    }

    void closed(int code) { if (endsSession(code)) { sessionId = null; seq = null; resumeUrl = null; } }

    static String json(Object o) {
        try { return KernelEvent.MAPPER.writeValueAsString(o); } catch (Exception e) { throw new IllegalStateException(e); }
    }

    // ── Transport ─────────────────────────────────────────────────────────────

    volatile WebSocket socket;
    volatile boolean stopped = false;
    final AtomicLong generation = new AtomicLong();
    final HttpClient http = HttpClient.newHttpClient();

    /** Sends a frame now (presence, a beat); false when not connected. */
    boolean send(String frame) {
        WebSocket ws = socket;
        if (ws == null || frame == null) return false;
        try { synchronized (this) { ws.sendText(frame, true).get(10, TimeUnit.SECONDS); } return true; }
        catch (Exception e) { return false; }
    }

    void stop() {
        stopped = true;
        WebSocket ws = socket;
        if (ws != null) try { ws.sendClose(1000, "bye"); } catch (Exception ignored) { }
    }

    /**
     * Connects and stays connected until {@link #stop} or a fatal close; {@code gatewayUrl} is the url
     * from GET /gateway/bot (a resume uses resume_gateway_url).
     */
    void runForever(java.util.function.Supplier<String> gatewayUrl) {
        long backoff = 1000;
        while (!stopped) {
            long gen = generation.incrementAndGet();
            CompletableFuture<Integer> done = new CompletableFuture<>();
            current = done;
            hello = new CountDownLatch(1);
            boolean wasReady = false;
            try {
                String url = (sessionId != null && resumeUrl != null ? resumeUrl : gatewayUrl.get());
                if (url == null) throw new IllegalStateException("no gateway url");
                listener.state("connecting");
                socket = http.newWebSocketBuilder().connectTimeout(java.time.Duration.ofSeconds(15))
                        .buildAsync(URI.create(url.replaceAll("/+$", "") + "/?v=10&encoding=json"), new Socket(gen, done))
                        .get(20, TimeUnit.SECONDS);
                startHeartbeat(gen, done);
                int code = done.get();
                wasReady = sessionId != null;
                socket = null;
                if (stopped) return;
                if (fatal(code)) { listener.fatal(code, closeReason(code)); return; }
                closed(code);
                listener.state("reconnecting");
            } catch (Exception e) {
                socket = null;
                listener.state("offline: " + e.getMessage());
            }
            if (wasReady) backoff = 1000;
            try {
                Thread.sleep(waitBeforeIdentify ? 1000 + new Random().nextInt(4000) : backoff);
            } catch (InterruptedException ie) { return; }
            waitBeforeIdentify = false;
            backoff = Math.min(backoff * 2, 60_000);
        }
    }

    volatile boolean waitBeforeIdentify = false;
    volatile CompletableFuture<Integer> current;
    volatile CountDownLatch hello = new CountDownLatch(1);

    void act(Actions a, long gen) {
        if (gen != generation.get()) return;
        for (String f : a.send()) send(f);
        if (a.waitBeforeIdentify()) waitBeforeIdentify = true;
        if (a.reconnect()) {
            WebSocket ws = socket;
            if (ws != null) try { ws.sendClose(4000, "reconnect"); } catch (Exception ignored) { }
            if (ws != null) ws.abort();
            CompletableFuture<Integer> d = current;
            if (d != null) d.complete(4000);
        }
    }

    void startHeartbeat(long gen, CompletableFuture<Integer> done) {
        Thread.ofVirtual().start(() -> {
            try {
                if (!hello.await(30, TimeUnit.SECONDS)) { act(new Actions(List.of(), true, false), gen); return; }
                Thread.sleep((long) (heartbeatWait() * Math.random()));
                while (!done.isDone() && gen == generation.get()) {
                    act(beat(), gen);
                    Thread.sleep(heartbeatWait());
                }
            } catch (InterruptedException ignored) { }
        });
    }

    /** heartbeat_interval from Hello (the beat thread waits for Hello first). */
    long heartbeatWait() { return Math.max(100, heartbeatInterval); }

    final class Socket implements WebSocket.Listener {
        final long gen;
        final CompletableFuture<Integer> done;
        final StringBuilder buf = new StringBuilder();

        Socket(long gen, CompletableFuture<Integer> done) { this.gen = gen; this.done = done; }

        @Override public void onOpen(WebSocket ws) {
            if (gen == generation.get()) socket = ws;        // Hello may arrive before buildAsync returns
            ws.request(1);
        }

        @Override public CompletionStage<?> onText(WebSocket ws, CharSequence data, boolean last) {
            buf.append(data);
            if (last) {
                String frame = buf.toString();
                buf.setLength(0);
                try { act(onFrame(frame), gen); }
                catch (Exception e) { System.err.println("[DISCORD] gateway frame error: " + e.getMessage()); }
            }
            ws.request(1);
            return null;
        }

        @Override public CompletionStage<?> onClose(WebSocket ws, int statusCode, String reason) {
            done.complete(statusCode);
            return null;
        }

        @Override public void onError(WebSocket ws, Throwable error) {
            done.complete(4000);
        }
    }
}
