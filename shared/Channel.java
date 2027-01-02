// Shared helper — included via //SOURCES by Kiwi channel plugins (telegram, console, …).
// No JBang header (not an entry point). Depends only on KernelEvent + PluginBase
// (provided by the including plugin's //SOURCES).
//
// The channel contract. A channel is a plugin that connects the owner's conversations somewhere
// (a chat app, a terminal) to the bus; it implements only a Surface (how to show things there) and
// feeds what the user types to inbound(...). Everything else is the same for every channel and
// lives here, so a new channel (WhatsApp, Discord, …) never re-implements it:
//
//   Sessions   each conversation has a stable sessionId "<prefix>-<conversation>" ("-<random>"
//              after /reset); the prefix is the channel id unless the channel keeps an older one. A channel shows only events of its own sessions.
//   Inbound    chat.prompt {text}, sessionId = the conversation's session, source = the channel.
//              Deny-by-default: only allowed users reach the bus (<CHANNEL>_ALLOWED_USERS,
//              comma-separated; "*" opens it). Built-in commands: /help, /reset (new session),
//              /cancel; any other "/…" goes to the assistant as text.
//   Voice      voice(conversation, user, language, seconds, download): a voice/audio message
//              (≤ 10 min) is downloaded, transcribed by the channel's Transcriber in the user's
//              language (transcribeWith; Telegram uses tool.audio.transcribe), echoed as "🎤 <text>"
//              and prompted like typed text; the audio is deleted after. No model sees the audio; a
//              secret is never taken by voice. While the user talks by voice, each answer also comes
//              spoken (speakWith; Surface.voice) — typed text switches back to text only.
//   Photo      a photo (photo(); describeWith, e.g. tool.vision.describe) becomes text the same way:
//              "📷 (foto) <description>" plus its caption, prompted like typed text; the picture is
//              deleted once described. No model of the conversation sees the image.
//   Outbound   chat.thinking {status}, chat.typing {text}, chat.response {response} for its sessions;
//              workspace.file.updated {path} files announced during a request are sent together
//              with its chat.response (a background notice — "segundo plano" — keeps them for the
//              final answer). A channel given a Renderer (renderWith) sends a drawing (.svg .mmd
//              .vl.json) as its PNG and a document (.md .html) as its PDF plus the original.
//   Secrets    secret.elicit {sessionId, key, prompt} for one of its sessions: the user's next
//              message goes straight to the vault (secret.set), never to the model; the channel may
//              erase it (Surface.redact); once the vault answers, the assistant is told what was
//              saved (and retries), what was not, and what the person gave up.
//   Words      what happened (a photo not received, a secret cancelled) goes to the assistant as a
//              note, and it says it in the person's language; only what must be said without it (a
//              secret, a refusal, quiet hours, help) is the channel's, from plugin.json
//              "config.texts" {en: {key: text}, pt: {…}} — no line for a person lives in the code.
//   Owner      owner.notify {text, icon?, to?} (e.g. a pending approval): shown in every owner conversation —
//              the allowed users' private conversations plus those seen since start — as
//              "<icon> text" (icon 🔔 by default; "" for a text that brings its own). With to (a
//              principal's id, or a list: a recado) it goes only to those principals' conversations.
//              With ack (an id) it can be answered "seen": a button where the surface has one
//              (Surface.notice), else "/visto <id>"; either publishes notice.ack {id, account}. With
//              voice it is also spoken, where the channel can speak (speakWith).
//              system.error {source, message} (a problem nobody resolved, reported by the kernel):
//              shown the same way, as "⚠️ source: message" — except one this channel itself raised,
//              and, while the triage is alive (triage.alive), any but the triage's own: the triage
//              turns it into a numbered incident note.
//   Send       system.<channel>.send {message, sessionId?}: to one conversation, or to every owner
//              conversation. sessionId may also name an owner conversation directly ("123456789") or
//              a session of it that no longer lives (after a restart or /reset), so a routine's
//              saved target keeps working. Asked from a principal's session, it reaches only her own
//              conversations.
//   Access     optional, generic (docs/kiwi/family-f1-redesenho.md §3): the channel announces the
//              accounts it allows by its own configuration and its session prefix (announce():
//              channel.accounts {channel, prefix, accounts}) and applies the last access.policy it
//              heard — a principal's account gets in (and out) with no restart, a revoked session's
//              does not; someone not let in may send "/entrar <code>" in her private conversation,
//              which the channel only passes on as channel.join {account, code} (channel.refused {channel,
//              account, reason} brings the refusal, said with the channel's own text); with a policy heard,
//              a group gives each person her own session, "<prefix>-<group>:<user>" (the policy
//              decides what it reaches), and "/espaco <space>" there is passed on as channel.link
//              {account, conversation, space}; owner notices and system errors go only to principals with "notices";
//              owner.notify {to} names principals or areas (a principal's "areas"); a send stays in
//              the conversations of whoever asks (the "principal" the kernel stamps on the request).
//              No policy heard: exactly the rules above. The channel never knows who publishes the
//              policy, nor what a principal is beyond these fields.
//
// Approvals need no channel code: the owner answers in any channel's conversation and the
// assistant records the decision; every channel inherits the same gate.

import com.fasterxml.jackson.databind.JsonNode;
import java.io.OutputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.*;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.Supplier;

public final class Channel {

    /** What a concrete channel knows how to do in one of its conversations. */
    public interface Surface {
        void text(String conversation, String text);
        /** A status line while the request runs (Telegram keeps it to edit it into the answer). */
        default void thinking(String conversation, String status) { text(conversation, status); }
        /** The answer to the request. */
        default void response(String conversation, String text) { text(conversation, text); }
        /** Activity: a streamed chunk or just "typing…"; ignored by default. */
        default void typing(String conversation, String chunk) {}
        /** A file produced for the conversation. */
        default void file(String conversation, Path file) { text(conversation, "📎 " + file.getFileName() + " — " + file); }
        /** Erase the message that carried a captured secret (ref = what inbound was given). */
        default void redact(String conversation, Object ref) {}
        /** An answer spoken (an audio file); by default sent as a file. */
        default void voice(String conversation, Path audio) { file(conversation, audio); }
        /** A notice that can be answered "seen" (owner.notify with ack): by default, with how to answer. */
        default void notice(String conversation, String text, String ack) { text(conversation, text + "\n" + Channel.text("seen", "id", ack)); }
        /** The request is over (stop typing indicators and the like). */
        default void idle(String conversation) {}
    }

    /** Optional declarative slash-command handler (implemented by SlashCommands, zero coupling here). */
    public interface CommandHandler {
        boolean dispatch(String cmd, String arg, String conversation, String sessionId, boolean pt);
        boolean handleEvent(KernelEvent ev, boolean pt);
        default String helpLines(boolean pt) { return ""; }
    }

    volatile CommandHandler commandHandler = null;

    /** Attaches a declarative slash-command handler to this channel. */
    public Channel withCommands(CommandHandler h) {
        this.commandHandler = h;
        return this;
    }

    /** The language of the channel's own lines: Portuguese, else English (the system's, or the plugin's "language"). */
    public static volatile boolean pt = Locale.getDefault().getLanguage().equals("pt");

    /** A line of the channel's own, in the owner's language; what the agents say is theirs. */
    public static String say(String english, String portuguese) { return pt ? portuguese : english; }

    /** The channel's texts, plugin.json "config.texts" {pt: {key: text}, en: {…}}: what must be said without the assistant. */
    public static volatile JsonNode texts = KernelEvent.MAPPER.createObjectNode();

    /** One of them in the channel's language, "{name}" filled from the name, value pairs. */
    public static String text(String key, String... pairs) { return textIn(pt ? "pt" : "en", key, pairs); }

    /** In a given language; missing there it is said in English, and missing there too, by its key: never silence (an empty one is the owner's choice to say nothing). */
    static String textIn(String language, String key, String... pairs) {
        JsonNode t = texts.path(language).path(key);
        if (!t.isTextual()) {
            System.err.println("[CHANNEL] plugin.json config.texts has no \"" + key + "\" in " + language);
            t = texts.path("en").path(key);
        }
        String line = t.isTextual() ? t.asText() : key;
        for (int i = 0; i + 1 < pairs.length; i += 2) line = line.replace("{" + pairs[i] + "}", pairs[i + 1]);
        return line;
    }

    /** What the assistant gets once every secret asked is in the vault. */
    public static final String SECRET_NUDGE = "The requested secret was set successfully. Run again the action that asked for it.";
    static final String BACKGROUND_MARK = "segundo plano";

    public final String id;
    final String prefix;
    final Surface surface;
    final Set<String> allowedUsers;
    final boolean allowAll;
    final Supplier<OutputStream> bus;

    record PendingSecret(String key, String prompt) {}

    /** The secrets of one conversation on their way to the vault, until the assistant is told how it went. */
    static final class Vaulting {
        final String user;
        final Map<String, String> waiting = new HashMap<>();             // correlationId → key
        final List<String> saved = new ArrayList<>(), failed = new ArrayList<>(), cancelled = new ArrayList<>();
        Vaulting(String user) { this.user = user; }
    }

    final Map<String, String> sessionOf      = new ConcurrentHashMap<>();   // conversation → session
    final Map<String, String> conversationOf = new ConcurrentHashMap<>();   // session → conversation
    final Map<String, Set<Path>> pendingFiles = new ConcurrentHashMap<>();  // conversation → files
    final Map<String, Deque<PendingSecret>> awaitingSecret = new ConcurrentHashMap<>(); // conversation → FIFO queue
    final Map<String, Vaulting> vaulting = new HashMap<>();                 // conversation → …; guarded by awaitingSecret
    /** How long the vault has to answer before a secret counts as not saved. */
    static volatile long vaultWaitMs = 15_000;
    volatile Path allowedFileRoot = null;
    /** Further roots an absolute announced path may be in (the areas' folder: areas/<area>/…). */
    volatile List<Path> alsoFileRoots = List.of();
    static final String TRIAGE = "triage", TRIAGE_ALIVE = "triage.alive";
    /** Until when the triage counts as alive (its last triage.alive + 2.5 intervals). */
    volatile long triageUntil = 0;
    volatile java.util.function.Predicate<String> privateConversationFilter = c -> c != null && !c.startsWith("-");

    /** A principal of the access policy, as far as this channel cares. */
    record Principal(String id, String name, boolean notices, boolean primary, String home,
                     Set<String> conversations, List<String> sessions, Set<String> areas, String quiet) {
        boolean owns(String sessionId) { return covers(sessions, sessionId); }
    }

    /** The machine's clock for quiet hours (tests set it). */
    static volatile java.util.function.Supplier<java.time.LocalTime> clock = java.time.LocalTime::now;

    /** "21:00-07:00" (crossing midnight is fine): the end when {@code now} is inside, else null. */
    static String quietUntil(String quiet, java.time.LocalTime now) {
        if (quiet == null || !quiet.matches("\\d{2}:\\d{2}-\\d{2}:\\d{2}")) return null;
        try {
            var from = java.time.LocalTime.parse(quiet.substring(0, 5));
            var to = java.time.LocalTime.parse(quiet.substring(6));
            boolean in = from.isBefore(to) ? !now.isBefore(from) && now.isBefore(to) : !now.isBefore(from) || now.isBefore(to);
            return in ? quiet.substring(6) : null;
        } catch (Exception e) { return null; }
    }

    /** A session is covered by a prefix when it equals it or starts with it followed by "-". */
    static boolean covers(Collection<String> prefixes, String sessionId) {
        if (sessionId == null) return false;
        for (String s : prefixes) if (sessionId.equals(s) || sessionId.startsWith(s + "-")) return true;
        return false;
    }

    /** The last access.policy heard (null: none, the channel's own rules alone). */
    volatile List<Principal> principals = null;
    /** Its revokedSessions: conversations that may no longer talk to Kiwi. */
    volatile List<String> revoked = List.of();

    /** access.policy: keeps the principals and, of their accounts, this channel's conversations. */
    void policy(JsonNode p) {
        List<Principal> list = new ArrayList<>();
        for (JsonNode n : p.path("principals")) {
            Set<String> mine = new LinkedHashSet<>();
            for (JsonNode a : n.path("accounts")) if (a.asText().startsWith(id + ":")) mine.add(a.asText().substring(id.length() + 1));
            List<String> sessions = new ArrayList<>();
            n.path("sessions").forEach(x -> sessions.add(x.asText()));
            Set<String> areas = new HashSet<>();
            n.path("areas").forEach(x -> areas.add(x.asText()));
            String pid = n.path("id").asText("");
            list.add(new Principal(pid, n.path("name").asText(pid), n.path("notices").asBoolean(false),
                    n.path("primary").asBoolean(false), n.path("home").asText("").strip(),
                    mine, sessions, Set.copyOf(areas), n.path("quiet").asText("")));
        }
        List<String> gone = new ArrayList<>();
        p.path("revokedSessions").forEach(x -> gone.add(x.asText()));
        revoked = List.copyOf(gone);
        principals = List.copyOf(list);
    }

    /** The principal holding this conversation's account, or null. */
    Principal principalOf(String conversation) {
        List<Principal> ps = principals;
        if (ps == null || conversation == null) return null;
        for (Principal pr : ps) if (pr.conversations().contains(conversation)) return pr;
        return null;
    }

    /** The policy's principal with this id, or null. */
    Principal principal(String principalId) {
        List<Principal> ps = principals;
        if (ps == null || principalId == null) return null;
        for (Principal pr : ps) if (pr.id().equals(principalId)) return pr;
        return null;
    }

    /** A channel rebuilt with a new allow-list (pairing) keeps the access policy it heard. */
    public Channel keepAccessOf(Channel previous) {
        if (previous != null) principals = previous.principals;
        return this;
    }

    /** channel.accounts: the accounts this channel allows by its own configuration, and its session prefix. */
    public void announce() {
        List<String> mine = new ArrayList<>();
        for (String u : allowedUsers) if (privateConversationFilter.test(u)) mine.add(u);
        publish(KernelEvent.of("channel.accounts", json(Map.of("channel", id, "prefix", prefix, "accounts", mine)), id));
    }

    /** Configures which conversation ids count as private owner DMs (excluded: group chats starting with '-'). */
    public Channel privateConversations(java.util.function.Predicate<String> filter) {
        if (filter != null) this.privateConversationFilter = filter;
        return this;
    }

    /**
     * Turns a file the chat cannot show as it is into one it can (e.g. tool.render: a chart's SVG or
     * Vega-Lite → PNG, a Markdown report → PDF); null when it could not.
     */
    public interface Renderer { Path render(Path source, String format); }

    volatile Renderer renderer = null;

    /**
     * A channel whose chat shows images and PDFs but not their source sends, for a file of
     * {@link #renderedAs}, the rendered one instead: a drawing only as its PNG, a document as its PDF
     * plus the original (the editable one). A file already rendered in the same answer is not
     * rendered again; a render that fails sends the original, as before.
     */
    public Channel renderWith(Renderer r) {
        this.renderer = r;
        return this;
    }

    /** What a chat shows instead of a file: "png" (a drawing), "pdf" (a document), null (as it is). */
    public static String renderedAs(String fileName) {
        String n = fileName.toLowerCase(Locale.ROOT);
        if (n.endsWith(".svg") || n.endsWith(".mmd") || n.endsWith(".mermaid") || n.endsWith(".vl.json")) return "png";
        if (n.endsWith(".md") || n.endsWith(".markdown") || n.endsWith(".html") || n.endsWith(".htm")) return "pdf";
        return null;
    }

    /** The file name without its extension (".vl.json" counts as one). */
    public static String baseName(String fileName) {
        String n = fileName.toLowerCase(Locale.ROOT).endsWith(".vl.json") ? fileName.substring(0, fileName.length() - 8) : fileName;
        int dot = n.lastIndexOf('.');
        return dot > 0 ? n.substring(0, dot) : n;
    }

    /** Sends the files of one answer, rendered where the chat needs it. */
    void deliver(String c, Collection<Path> files) {
        List<Path> all = new ArrayList<>(files);
        for (Path f : all) {
            if (f.getFileName().toString().startsWith(".") || !Files.isRegularFile(f)) continue;
            String format = renderer == null ? null : renderedAs(f.getFileName().toString());
            if (format == null) { surface.file(c, f); continue; }
            if (alreadyRendered(all, f, format)) {                    // its PNG/PDF is in this answer too
                if (format.equals("pdf")) surface.file(c, f);          // a document's original still goes
                continue;
            }
            Path shown = null;
            try { shown = renderer.render(f, format); } catch (Exception e) {
                System.err.println("[CHANNEL] render of " + f.getFileName() + " failed: " + e.getMessage());
            }
            if (shown != null && Files.isRegularFile(shown)) surface.file(c, shown);
            if (shown == null || format.equals("pdf")) surface.file(c, f);
        }
    }

    /** The answer already carries this file rendered (same folder and name, the format's extension). */
    static boolean alreadyRendered(List<Path> files, Path f, String format) {
        String want = baseName(f.getFileName().toString()) + "." + format;
        for (Path o : files)
            if (o != f && Objects.equals(o.getParent(), f.getParent()) && o.getFileName().toString().equalsIgnoreCase(want)) return true;
        return false;
    }

    /** Restricts workspace.file.updated deliveries strictly inside {@code root} (and the {@code also} roots). */
    public Channel restrictFilesTo(Path root, Path... also) {
        this.allowedFileRoot = root;
        this.alsoFileRoots = List.of(also);
        return this;
    }

    /** Validates and canonicalizes a file path received from workspace.file.updated. */
    Path safeWorkspaceFile(String raw) {
        if (raw == null || raw.isBlank() || raw.indexOf('\0') >= 0) return null;
        try {
            Path parsed = Path.of(raw);
            for (Path seg : parsed) {
                String s = seg.toString().toLowerCase(Locale.ROOT);
                // equipe/ is the team's own notebook (lessons learned): written in the owner's
                // session by colleagues, never a delivery to the owner.
                if ("..".equals(s) || "mind".equals(s) || "data".equals(s) || "logs".equals(s)
                        || "scratch".equals(s) || "equipe".equals(s) || ".git".equals(s) || s.startsWith(".env")) {
                    return null;
                }
            }
            if (Files.isSymbolicLink(parsed)) return null;
            String fname = parsed.getFileName() != null ? parsed.getFileName().toString().toLowerCase(Locale.ROOT) : "";
            if (fname.endsWith(".key") || fname.endsWith(".db") || fname.endsWith(".sqlite") || fname.endsWith(".pem")) {
                return null;
            }
            Path root = allowedFileRoot;
            if (root != null) {
                String rel = raw.replace('\\', '/');
                if (!parsed.isAbsolute() && rel.startsWith("workspace/")) rel = rel.substring("workspace/".length());
                if (parsed.isAbsolute()) for (Path other : alsoFileRoots) {
                    Path o = other.toAbsolutePath().normalize();
                    if (parsed.normalize().startsWith(o)) return SafePath.resolveWithin(o, o.relativize(parsed.normalize()).toString());
                }
                return SafePath.resolveWithin(root, rel);
            }
            return parsed.normalize();
        } catch (Exception e) {
            return null;
        }
    }

    /**
     * @param allowed the allow-list value (e.g. the TELEGRAM_ALLOWED_USERS env): comma-separated
     *                user ids, "*" for anyone, null/blank for nobody.
     */
    public Channel(String id, String allowed, Surface surface, Supplier<OutputStream> bus) {
        this(id, id, allowed, surface, bus);
    }

    /** @param prefix the session prefix (e.g. "tg" so existing Telegram conversations keep their history). */
    public Channel(String id, String prefix, String allowed, Surface surface, Supplier<OutputStream> bus) {
        this.id = id;
        this.prefix = prefix;
        this.surface = surface;
        this.bus = bus;
        this.allowAll = allowed != null && allowed.trim().equals("*");
        Set<String> users = new LinkedHashSet<>();
        if (allowed != null && !allowAll)
            for (String u : allowed.split(",")) if (!u.isBlank()) users.add(u.trim());
        this.allowedUsers = Collections.unmodifiableSet(users);
    }

    /** The allow-list variable for a channel id: telegram → TELEGRAM_ALLOWED_USERS. */
    public static String allowListEnv(String channelId) {
        return channelId.toUpperCase(Locale.ROOT).replaceAll("[^A-Z0-9]", "_") + "_ALLOWED_USERS";
    }

    public boolean allowed(String user) {
        if (covers(revoked, prefix + "-" + user)) return false;              // removed: not even by the channel's own list
        return allowAll || allowedUsers.contains(user) || principalOf(user) != null;
    }

    public String session(String conversation) { return session(conversation, null); }

    /**
     * The session of {@code user} in {@code conversation}: the conversation's own, or — in a group,
     * once an access policy is heard — hers alone there, "<prefix>-<group>:<user>". No policy: one
     * session per group, as before.
     */
    public String session(String conversation, String user) {
        return sessionOf.computeIfAbsent(seat(conversation, user), c -> {
            String s = prefix + "-" + c;
            conversationOf.put(s, conversation);
            return s;
        });
    }

    /** The key of a session: the conversation, or "<group>:<user>" for a person in a group (with a policy). */
    String seat(String conversation, String user) {
        return group(conversation, user) ? conversation + ":" + user : conversation;
    }

    /** A group conversation where each person has her own session (a policy is heard). */
    boolean group(String conversation, String user) {
        return principals != null && user != null && conversation != null && !conversation.equals(user)
                && !privateConversationFilter.test(conversation);
    }

    public String conversation(String sessionId) { return sessionId == null ? null : conversationOf.get(sessionId); }

    // ── User → bus ────────────────────────────────────────────────────────────

    /**
     * An invite (person.invite) from someone not let in: "/entrar <code>", in her own private
     * conversation. The channel only passes it on (channel.join); whoever keeps the access policy
     * decides, and answers: she is let in when the new policy arrives, or channel.refused says why
     * not. False when it is no invite, or nobody keeps a policy. Generic: no family here.
     */
    public boolean join(String conversation, String user, String text) {
        String[] w = text == null ? new String[0] : text.strip().split("\\s+");
        if (principals == null || w.length != 2 || !conversation.equals(user)
                || !(w[0].equalsIgnoreCase("/entrar") || w[0].equalsIgnoreCase("/join"))) return false;
        publish(KernelEvent.withSession("channel.join", json(Map.of("account", user, "code", w[1])), id, null));
        return true;
    }

    /**
     * What the user typed in a conversation. {@code ref} identifies the message for
     * {@link Surface#redact} (e.g. a Telegram message id); may be null.
     */
    public void inbound(String conversation, String user, String text, Object ref) {
        if (text == null) return;
        text = text.strip();
        if (!allowed(user)) {
            if (!join(conversation, user, text)) deny(conversation, user);
            return;
        }
        PendingSecret current = null, next = null;
        String corr = null;
        boolean cancelled = false;
        synchronized (awaitingSecret) {
            Deque<PendingSecret> q = awaitingSecret.get(conversation);
            if (q != null && !q.isEmpty() && !text.isEmpty()) {
                Vaulting v = vaulting.computeIfAbsent(conversation, c -> new Vaulting(user));
                if (text.equalsIgnoreCase("/cancel")) {
                    for (PendingSecret p : awaitingSecret.remove(conversation)) v.cancelled.add(p.key());
                    cancelled = true;
                } else {
                    current = q.pollFirst();
                    next = q.peekFirst();
                    if (q.isEmpty()) awaitingSecret.remove(conversation);
                    v.waiting.put(corr = "secret-" + UUID.randomUUID(), current.key());
                }
            }
        }
        if (cancelled) { vaulted(conversation); return; }
        if (current != null) {
            publish(KernelEvent.withCorrelation("capability.invoke", json(Map.of("name", "secret.set",
                    "input", Map.of("key", current.key(), "value", text))), id, corr, session(conversation, user)));   // whose it is
            surface.redact(conversation, ref);
            if (next != null) promptSecret(conversation, next);
            String sent = corr;
            Thread.ofVirtual().start(() -> {
                try { Thread.sleep(vaultWaitMs); } catch (InterruptedException e) { return; }
                vaultAnswered(sent, false);
            });
            return;
        }
        if (text.isEmpty()) return;
        voiceMode.remove(conversation);
        String[] split = text.split("\\s+", 2);
        String cmd = split[0].toLowerCase(Locale.ROOT);
        String arg = split.length > 1 ? split[1].strip() : "";
        switch (cmd) {
            case "/help", "/start" -> {
                String base = text("help");
                CommandHandler ch = commandHandler;
                String extra = ch != null ? ch.helpLines(pt) : "";
                surface.text(conversation, extra.isEmpty() ? base : base + "\n\n" + extra);
            }
            case "/reset" -> {
                String seat = seat(conversation, user);                       // in a group: only hers
                String old = sessionOf.remove(seat);
                if (old != null) conversationOf.remove(old);
                String s = prefix + "-" + seat + "-" + UUID.randomUUID().toString().substring(0, 8);
                sessionOf.put(seat, s);
                conversationOf.put(s, conversation);
                pendingFiles.remove(conversation);
                surface.idle(conversation);
                surface.text(conversation, DONE);
            }
            case "/cancel" -> surface.text(conversation, DONE);
            case "/visto", "/seen" -> {
                if (arg.isEmpty()) { surface.text(conversation, text("usage", "usage", cmd + " <id>")); return; }
                ack(conversation, user, arg);
            }
            case "/espaco", "/space" -> {
                if (!group(conversation, user)) { surface.text(conversation, text("onlyInGroup", "usage", cmd)); return; }
                publish(KernelEvent.withSession("channel.link", json(Map.of("account", user, "conversation", conversation,
                        "space", arg)), id, null));
                surface.text(conversation, DONE);
            }
            default -> {
                CommandHandler ch = commandHandler;
                if (text.startsWith("/") && ch != null && ch.dispatch(cmd, arg, conversation, session(conversation, user), pt)) return;
                prompt(conversation, user, text);
            }
        }
    }

    // ── Voice ─────────────────────────────────────────────────────────────────

    /** Speech to text (e.g. tool.audio.transcribe): a recorded file → what was said; language may be "". */
    public interface Transcriber { String transcribe(Path audio, String language) throws Exception; }

    /** Text to speech (e.g. tool.audio.speak): what to say → an audio file the surface can send as voice. */
    public interface Speaker { Path speak(String text, String language) throws Exception; }

    /** Fetches a voice message's audio to a local file (the channel's download). */
    public interface Download { Path fetch() throws Exception; }

    /** The longest voice message transcribed (10 minutes). */
    public static final int MAX_VOICE_SECONDS = 600;

    volatile Transcriber transcriber = null;
    volatile Speaker speaker = null;
    /** Conversations whose user last spoke by voice → their language: the answers go spoken too. */
    final Map<String, String> voiceMode = new ConcurrentHashMap<>();

    /** A channel that can send voice answers them by voice while the user talks by voice. */
    public Channel speakWith(Speaker s) {
        this.speaker = s;
        return this;
    }

    /** Picture to text (e.g. tool.vision.describe): a received photo → what it shows; question may be "". */
    public interface Describer { String describe(Path picture, String question) throws Exception; }

    volatile Describer describer = null;

    /** A channel that receives photos turns them into text with {@code d}. */
    public Channel describeWith(Describer d) {
        this.describer = d;
        return this;
    }

    /**
     * A photo: downloaded, described and sent as the user's prompt — "📷 (foto) <description>",
     * then her caption — like typed text, never a command and never a secret. The picture is
     * deleted once described. Same allow-list as {@link #inbound}.
     */
    public void photo(String conversation, String user, String caption, Download download) {
        if (!allowed(user)) { deny(conversation, user); return; }
        if (hasPendingSecret(conversation)) {
            surface.text(conversation, "🔐 " + text("secretTextOnly"));
            return;
        }
        String said = null, problem = null;
        String asked = caption == null ? "" : caption.strip();
        if (describer == null) problem = "nothing here reads photos yet (the tool-vision plugin does it)";
        else {
            Path picture = null;
            try {
                picture = download.fetch();
                said = describer.describe(picture, "");
                if (said == null || said.isBlank()) problem = "nothing could be seen in it";
            } catch (Exception e) {
                problem = String.valueOf(e.getMessage());
                System.err.println("[CHANNEL] photo in " + conversation + " failed: " + noAddress(problem));
            } finally {
                if (picture != null) try { Files.deleteIfExists(picture); } catch (Exception ignored) {}
            }
        }
        if (problem != null) {
            failed(conversation, user, "a photo", problem, asked);
            return;
        }
        voiceMode.remove(conversation);
        prompt(conversation, user, PHOTO + said.strip() + (asked.isEmpty() ? "" : "\n\n" + asked));
    }

    static final java.util.regex.Pattern AREA_NAME = java.util.regex.Pattern.compile("[a-z0-9][a-z0-9_-]{0,63}");

    /**
     * Root folder where an uploaded file from {@code user} is stored so relative paths resolve
     * inside her own area (FileSystemTool, PdfTool, CalendarTool): {@code workspaceRoot} when there
     * is no policy or she is primary; {@code areasRoot/<home>} for a non-primary principal.
     */
    public Path uploadRoot(String user, Path workspaceRoot, Path areasRoot) {
        Principal pr = principalOf(user);
        if (pr == null || pr.primary() || pr.home().isBlank() || areasRoot == null) return workspaceRoot;
        if (!AREA_NAME.matcher(pr.home()).matches())
            throw new SecurityException("invalid home area name: " + pr.home());
        return areasRoot.resolve(pr.home()).normalize();
    }

    /** Sanitizes an untrusted uploaded filename to a safe basename (no separators or leading dots). */
    public static String safeFileName(String raw) {
        String base = raw == null ? "" : raw.replace('\\', '/');
        int slash = base.lastIndexOf('/');
        if (slash >= 0) base = base.substring(slash + 1);
        String clean = base.replaceAll("[^A-Za-z0-9._-]", "_").replaceAll("^[._]+", "");
        return clean.isBlank() ? "file" : clean;
    }

    /** True when the uploaded file is an image by MIME type or extension. */
    public static boolean isImageFile(Path file, String mimeType) {
        if (mimeType != null && mimeType.toLowerCase(Locale.ROOT).startsWith("image/")) return true;
        if (file == null || file.getFileName() == null) return false;
        String n = file.getFileName().toString().toLowerCase(Locale.ROOT);
        return n.endsWith(".jpg") || n.endsWith(".jpeg") || n.endsWith(".png")
                || n.endsWith(".webp") || n.endsWith(".gif");
    }

    /**
     * An uploaded document/file: downloaded and saved under {@code root}, then sent as the user's
     * prompt with its workspace-relative path (never a command and never a secret). When the file
     * is an image and a {@link Describer} is wired, it is also described automatically without
     * deleting the saved file (Option B). Same allow-list as {@link #inbound}.
     */
    public void document(String conversation, String user, String caption, String mimeType, Path root, Download download) {
        if (!allowed(user)) { deny(conversation, user); return; }
        if (hasPendingSecret(conversation)) {
            surface.text(conversation, "🔐 " + text("secretTextOnly"));
            return;
        }
        String asked = caption == null ? "" : caption.strip();
        Path saved = null;
        String problem = null;
        try {
            saved = download.fetch();
            if (saved == null) problem = "it could not be saved";
        } catch (Exception e) {
            problem = String.valueOf(e.getMessage());
            System.err.println("[CHANNEL] document in " + conversation + " failed: " + noAddress(problem));
        }
        if (problem != null) {
            failed(conversation, user, "a file", problem, asked);
            return;
        }
        String rel;
        if (root != null) {
            Path normRoot = root.toAbsolutePath().normalize();
            Path normSaved = saved.toAbsolutePath().normalize();
            if (!normSaved.startsWith(normRoot)) {
                failed(conversation, user, "a file", "it was saved outside the folder allowed for it", asked);
                return;
            }
            rel = normRoot.relativize(normSaved).toString().replace('\\', '/');
        } else {
            rel = saved.getFileName().toString();
        }
        String description = null;
        if (isImageFile(saved, mimeType) && describer != null) {
            try {
                String d = describer.describe(saved, "");
                if (d != null && !d.isBlank()) description = d.strip();
            } catch (Exception e) {
                System.err.println("[CHANNEL] image document description in " + conversation + " failed: " + e.getMessage());
            }
        }
        voiceMode.remove(conversation);
        String mimeNote = (mimeType != null && !mimeType.isBlank()) ? " (" + mimeType.strip() + ")" : "";
        StringBuilder body = new StringBuilder();
        body.append("[Received file: " + rel + mimeNote + "]");
        if (description != null) body.append("\n").append(PHOTO).append(description);
        if (!asked.isEmpty()) body.append("\n\n").append(asked);
        prompt(conversation, user, body.toString());
    }

    /** A channel that receives voice messages turns them into text with {@code t}. */
    public Channel transcribeWith(Transcriber t) {
        this.transcriber = t;
        return this;
    }

    /**
     * A voice or audio message: downloaded, transcribed, echoed ("🎤 …") and sent as the user's
     * prompt — the same as typed text, but never a command and never a secret. The audio file is
     * deleted once read. Same allow-list as {@link #inbound}.
     */
    public void voice(String conversation, String user, String language, int seconds, Download download) {
        if (!allowed(user)) { deny(conversation, user); return; }
        if (hasPendingSecret(conversation)) {
            surface.text(conversation, "🔐 " + text("secretTextOnly"));
            return;
        }
        String said = null, problem = null;
        if (transcriber == null) problem = "nothing here listens to voice messages (the tool-audio plugin does it)";
        else if (seconds > MAX_VOICE_SECONDS) problem = "it is " + seconds / 60 + " min long and the limit is " + MAX_VOICE_SECONDS / 60 + " min";
        else {
            Path audio = null;
            try {
                audio = download.fetch();
                said = transcriber.transcribe(audio, language == null ? "" : language);
                if (said == null || said.isBlank()) problem = "nothing could be understood in it";
            } catch (Exception e) {
                problem = String.valueOf(e.getMessage());
                System.err.println("[CHANNEL] voice in " + conversation + " failed: " + noAddress(problem));
            } finally {
                if (audio != null) try { Files.deleteIfExists(audio); } catch (Exception ignored) {}
            }
        }
        if (problem != null) {
            failed(conversation, user, "a voice message", problem, "");
            return;
        }
        said = said.strip();
        voiceMode.put(conversation, language == null ? "" : language);
        prompt(conversation, user, said);
    }

    /** The longest answer spoken; a longer one is cut at a sentence and points to the text. */
    public static final int MAX_SPOKEN_CHARS = 1200;

    /**
     * In voice mode, sends the spoken answer; also sends the written text only if the answer has
     * content that cannot be heard (links, code blocks, tables, or truncated past MAX_SPOKEN_CHARS)
     * or if speech synthesis fails.
     */
    void deliverResponse(String c, String text) {
        String language = voiceMode.get(c);
        Speaker s = speaker;
        if (language == null || s == null) {
            surface.idle(c);
            surface.response(c, text);
            return;
        }
        String said = speakable(text, language.isBlank() ? pt ? "pt" : "en" : language.toLowerCase(Locale.ROOT).split("[-_]")[0]);
        if (said.isBlank()) {
            surface.idle(c);
            surface.response(c, text);
            return;
        }
        boolean writtenNeeded = needsWrittenCopy(text, said);
        if (writtenNeeded) {
            surface.idle(c);
            surface.response(c, text);
        }
        Thread.ofVirtual().start(() -> {
            Path audio = null;
            try {
                audio = s.speak(said, language);
                if (audio != null) {
                    if (!writtenNeeded) surface.idle(c);
                    surface.voice(c, audio);
                } else if (!writtenNeeded) {
                    surface.idle(c);
                    surface.response(c, text);
                }
            } catch (Exception e) {
                System.err.println("[CHANNEL] spoken answer in " + c + " failed: " + e.getMessage());
                if (!writtenNeeded) {
                    surface.idle(c);
                    surface.response(c, text);
                }
            } finally {
                if (audio != null) try { Files.deleteIfExists(audio); } catch (Exception ignored) {}
            }
        });
    }

    static boolean needsWrittenCopy(String markdown, String spoken) {
        if (markdown == null) return false;
        for (JsonNode t : texts) if (spoken.endsWith("\n" + t.path("spokenRest").asText("spokenRest"))) return true;   // cut (only then a line break before it)
        return markdown.contains("```")
                || markdown.contains("http://")
                || markdown.contains("https://")
                || markdown.contains("\n|");
    }

    /**
     * An answer as it is read aloud: Markdown marks, code and links' addresses dropped (a link says
     * its text), one sentence per line; past {@link #MAX_SPOKEN_CHARS} cut at a sentence, pointing
     * to the written answer.
     */
    public static String speakable(String markdown) { return speakable(markdown, pt ? "pt" : "en"); }

    /** {@code language}: the one it is spoken in, for the pointer to the written answer. */
    static String speakable(String markdown, String language) {
        if (markdown == null) return "";
        String t = markdown.replaceAll("(?s)```.*?```", " ")
                .replaceAll("!\\[[^\\]]*\\]\\([^)]*\\)", " ")
                .replaceAll("\\[([^\\]]+)\\]\\([^)]*\\)", "$1")
                .replaceAll("https?://\\S+", " ")
                .replaceAll("`([^`]*)`", "$1")
                .replaceAll("(?m)^\\s{0,3}(#{1,6}|>|[-*+]|\\d+[.)])\\s+", "")
                .replaceAll("[*_~|]+", "")
                .replaceAll("[ \\t]+", " ")
                .replaceAll("\\s*\\n\\s*", "\n")
                .strip();
        if (t.length() <= MAX_SPOKEN_CHARS) return t;
        String cut = t.substring(0, MAX_SPOKEN_CHARS);
        int end = Math.max(Math.max(cut.lastIndexOf(". "), cut.lastIndexOf('\n')), Math.max(cut.lastIndexOf("! "), cut.lastIndexOf("? ")));
        return (end > MAX_SPOKEN_CHARS / 2 ? cut.substring(0, end + 1) : cut).strip() + "\n" + textIn(language, "spokenRest");
    }

    void deny(String conversation, String user) {
        tell(conversation, text("stranger", "id", user));
    }

    /** She saw a notice (a "Visto" button or /visto): notice.ack {id, account} for whoever sent it. */
    public void ack(String conversation, String user, String noticeId) {
        if (!allowed(user)) return;
        publish(KernelEvent.withSession("notice.ack", json(Map.of("id", noticeId, "account", user)), id, null));
        surface.text(conversation, DONE);
    }

    void prompt(String conversation, String text) { prompt(conversation, null, text); }

    void prompt(String conversation, String user, String text) {
        // A principal's quiet hours (docs/kiwi/family-f7-plano.md §3.5): her messages wait; notices to her still go.
        Principal who = principalOf(user != null ? user : conversation);
        String until = who == null ? null : quietUntil(who.quiet(), clock.get());
        if (until != null) {
            tell(conversation, text("quietHours", "name", who.name().isBlank() ? "" : ", " + who.name(), "time", until));
            return;
        }
        publish(KernelEvent.withSession("chat.prompt", json(Map.of("text", text)), id, session(conversation, user)));
    }

    /** A line of plugin.json; an empty one says nothing. */
    void tell(String conversation, String line) { if (!line.isBlank()) surface.text(conversation, line); }

    /** The answer to what needs no words, in any language. */
    static final String DONE = "👍";

    /** Opens the description of a photo (the assistant's mind.md knows it). */
    static final String PHOTO = "📷 (foto) ";

    static final String NOTE = "[A note from the channel; the person did not write it] ";

    static String language() { return pt ? "Portuguese" : "English"; }

    /** Something that happened here, for the assistant to say to the person in its own words; {@code theirs} is what they wrote with it. */
    void note(String conversation, String user, String what, String theirs) {
        prompt(conversation, user, NOTE + what
                + " Write in the language of this conversation, else in " + language() + "."
                + (theirs.isEmpty() ? "" : "\n\n" + theirs));
    }

    /** A problem without its addresses: a service's file address may carry the bot's token. */
    static String noAddress(String why) { return String.valueOf(why).replaceAll("(?i)\\bhttps?://\\S+", "(address)"); }

    /** An account just linked with the owner's code, for the assistant to welcome: a new conversation, so in the channel's language. */
    void welcome(String conversation, String user, String how) {
        prompt(conversation, user, NOTE + "This person has just linked this account (" + id + "): they are your owner, on a new device or app. "
                + "Welcome them in two or three short lines and say how to use you here: " + how + " Write in " + language() + ".");
    }

    /** What was sent did not get through. */
    void failed(String conversation, String user, String what, String why, String theirs) {
        note(conversation, user, "The person sent " + what + " and it did not reach you: " + noAddress(why)
                + ". Tell them in one line, with what they can do instead (send it again, or write it)."
                + (theirs.isEmpty() ? "" : " What they wrote with it follows."), theirs);
    }

    /** The vault's answer to a secret.set of this channel (or none in time: not saved). False when it is not ours. */
    boolean vaultAnswered(String correlationId, boolean ok) {
        String conversation = null;
        synchronized (awaitingSecret) {
            for (var e : vaulting.entrySet()) {
                String key = e.getValue().waiting.remove(correlationId);
                if (key == null) continue;
                (ok ? e.getValue().saved : e.getValue().failed).add(key);
                conversation = e.getKey();
                break;
            }
        }
        if (conversation == null) return false;
        vaulted(conversation);
        return true;
    }

    /** Tells the assistant, once, how the secrets it asked for went — when none is left to give or to confirm. */
    void vaulted(String conversation) {
        Vaulting v;
        synchronized (awaitingSecret) {
            v = vaulting.get(conversation);
            if (v == null || !v.waiting.isEmpty() || hasPendingSecret(conversation)) return;
            vaulting.remove(conversation);
        }
        if (v.failed.isEmpty() && v.cancelled.isEmpty()) {
            if (!v.saved.isEmpty()) prompt(conversation, v.user, SECRET_NUDGE);
            return;
        }
        note(conversation, v.user, (v.saved.isEmpty() ? "" : "Saved in the vault: " + String.join(", ", v.saved) + ". ")
                + (v.failed.isEmpty() ? "" : "NOT saved, the vault did not confirm it: " + String.join(", ", v.failed) + ". Ask for it again only if they want to try again. ")
                + (v.cancelled.isEmpty() ? "" : "The person gave up giving: " + String.join(", ", v.cancelled) + ". Do not ask for it again unless they want to. ")
                + "Tell them in one line.", "");
    }

    // ── Bus → user ────────────────────────────────────────────────────────────

    /** Routes one bus event to the surface; true when it belonged to this channel. */
    public boolean handle(KernelEvent ev) {
        CommandHandler ch = commandHandler;
        if (ch != null && ch.handleEvent(ev, pt)) return true;
        if (ev.correlationId() != null && ("capability.result".equals(ev.type()) || "capability.error".equals(ev.type())))
            return vaultAnswered(ev.correlationId(), "capability.result".equals(ev.type()));
        JsonNode p = tree(ev.payload());
        if ("access.policy".equals(ev.type())) { policy(p); return true; }
        if ("channel.refused".equals(ev.type())) {                     // an invite that lets nobody in
            String who = p.path("account").asText(""), why = p.path("reason").asText("");
            if (!id.equals(p.path("channel").asText()) || who.isEmpty() || !texts.path("en").has(why)) return false;
            tell(who, text(why, "id", who));
            return true;
        }
        if ("owner.notify".equals(ev.type())) {
            String text = p.path("text").asText(""), icon = p.path("icon").asText("🔔");
            if (text.isBlank()) return false;
            Set<String> to = noticeConversations(p.path("to"));
            String line = icon.isEmpty() ? text : icon + " " + text, ack = p.path("ack").asText("");
            to.forEach(c -> { if (ack.isEmpty()) surface.text(c, line); else surface.notice(c, line, ack); });
            Speaker say = speaker;
            if (p.path("voice").asBoolean(false) && say != null && !to.isEmpty())
                Thread.ofVirtual().start(() -> {                              // a recado "por voz": also spoken
                    try {
                        Path audio = say.speak(text, "");
                        if (audio != null) to.forEach(c -> surface.voice(c, audio));
                    } catch (Exception e) { System.err.println("[CHANNEL] spoken notice failed: " + e.getMessage()); }
                });
            return !to.isEmpty();
        }
        if (TRIAGE_ALIVE.equals(ev.type())) {
            triageUntil = System.currentTimeMillis() + 2_500L * Math.max(5, p.path("seconds").asInt(60));
            return true;
        }
        if ("system.error".equals(ev.type())) {
            String source = p.path("source").asText("?"), message = p.path("message").asText("");
            if (message.isBlank() || source.equalsIgnoreCase(id)) return false;   // its own problem it cannot show
            // The triage numbers it and tells the owner (⚠️ #N …); only its own problems come raw.
            if (System.currentTimeMillis() < triageUntil && !source.equalsIgnoreCase(TRIAGE)) return true;
            ownerConversations().forEach(c -> surface.text(c, "⚠️ " + source + ": " + message));
            return true;
        }
        if ("secret.elicit".equals(ev.type())) {
            String c = conversation(p.path("sessionId").asText(ev.sessionId()));
            if (c == null) return false;
            if (!privateConversationFilter.test(c)) {
                surface.text(c, "🔐 " + text("secretPrivate"));
                return true;
            }
            String key = p.path("key").asText("").strip();
            if (key.isEmpty()) return true;
            PendingSecret item = new PendingSecret(key, p.path("prompt").asText(key));
            boolean showNow = false;
            synchronized (awaitingSecret) {
                Deque<PendingSecret> q = awaitingSecret.computeIfAbsent(c, k -> new ArrayDeque<>());
                boolean dup = false;
                for (PendingSecret existing : q) if (existing.key().equals(key)) { dup = true; break; }
                if (!dup) {
                    showNow = q.isEmpty();
                    q.addLast(item);
                }
            }
            if (showNow) promptSecret(c, item);
            return true;
        }
        String c = ev.sessionId() == null ? null : target(ev.sessionId());   // also one from before a restart
        if (c == null) return false;                                   // not our session
        switch (ev.type()) {
            case "chat.thinking" -> surface.thinking(c, p.path("status").asText("⏳"));
            case "chat.typing"   -> surface.typing(c, p.path("text").asText(""));
            case "chat.response" -> {
                String text = p.isObject() && p.has("response") ? p.path("response").asText("") : ev.payload();
                deliverResponse(c, text);
                if (!text.contains(BACKGROUND_MARK)) {
                    Set<Path> files = pendingFiles.remove(c);
                    if (files != null) synchronized (files) { deliver(c, files); }
                }
            }
            case "workspace.file.updated" -> {
                String path = p.path("path").asText(null);
                Path safe = safeWorkspaceFile(path);
                if (safe != null)
                    pendingFiles.computeIfAbsent(c, k -> Collections.synchronizedSet(new LinkedHashSet<>())).add(safe);
            }
            default -> { return false; }
        }
        return true;
    }

    /**
     * Allowed users' private conversations (their id) plus every private DM conversation seen since
     * start; with a policy, minus the principals without "notices" and whoever is no longer let in, plus those with it.
     */
    public Set<String> ownerConversations() {
        Set<String> all = new LinkedHashSet<>();
        for (String u : allowedUsers) if (privateConversationFilter.test(u)) all.add(u);
        for (String c : sessionOf.keySet()) if (privateConversationFilter.test(c)) all.add(c);
        List<Principal> ps = principals;
        if (ps == null) return all;
        all.removeIf(c -> { Principal pr = principalOf(c); return !allowed(c) || pr != null && !pr.notices(); });   // nor who was let out
        for (Principal pr : ps) if (pr.notices()) pr.conversations().stream().filter(privateConversationFilter).forEach(all::add);
        return all;
    }

    /** Where a notice goes: the conversations of the principals in "to" (ids or areas, one or a list), else the owner's. */
    public Set<String> noticeConversations(JsonNode to) {
        if (to == null || to.isMissingNode() || to.isNull() || (to.isTextual() && to.asText().isBlank())) return ownerConversations();
        Set<String> ids = new HashSet<>();
        if (to.isArray()) to.forEach(t -> ids.add(t.asText())); else ids.add(to.asText());
        Set<String> all = new LinkedHashSet<>();
        List<Principal> ps = principals;
        if (ps != null) for (Principal pr : ps)
            if (ids.contains(pr.id()) || pr.areas().stream().anyMatch(ids::contains))
                pr.conversations().stream().filter(privateConversationFilter).forEach(all::add);
        return all;
    }

    /** system.<channel>.send {message, sessionId?} with nobody asking (a routine, a plugin). */
    public String send(String message, String sessionId) { return send(message, sessionId, null, null); }

    /**
     * system.<channel>.send {message, sessionId?}: to one of its sessions, or to every owner
     * conversation. {@code stamp} is the request's "principal" (set by the kernel; null: none, as
     * before): a principal reaches only her own conversations, and a conversation the policy knows
     * nobody in ({}) only itself ({@code callerSession}).
     */
    public String send(String message, String sessionId, JsonNode stamp, String callerSession) {
        if (message == null || message.isBlank()) throw new IllegalArgumentException("message is blank");
        boolean stamped = stamp != null && stamp.isObject();
        Principal who = stamped ? principal(stamp.path("id").asText(null)) : null;
        boolean stranger = stamped && who == null;
        if (sessionId != null && !sessionId.isBlank()) {
            String c = target(sessionId);
            if (c == null) throw new IllegalArgumentException("no conversation for session " + sessionId + " in " + id);
            boolean own = who != null ? who.conversations().contains(c) || who.owns(sessionId)
                        : !stranger || c.equals(conversation(callerSession));
            if (!own) throw new IllegalArgumentException("that conversation is not "
                    + (who != null ? who.name() + "'s" : "this one") + ": a message to another person is a recado");
            surface.text(c, message);
            return "sent";
        }
        if (stranger) throw new IllegalArgumentException("only to this conversation (sessionId)");
        Set<String> all = who == null || who.notices() ? ownerConversations()
                : new LinkedHashSet<>(who.conversations().stream().filter(privateConversationFilter).toList());
        all.forEach(c -> surface.text(c, message));
        return "sent to " + all.size() + " conversation(s)";
    }

    /**
     * Where a send addressed to {@code ref} goes: a live session's conversation, or — for targets saved
     * to outlive a session (a routine runs after restarts and /reset) — an owner conversation named
     * directly ("123456789") or through any session of it ("tg-123456789", "tg-123456789-1a2b3c4d").
     */
    String target(String ref) {
        String c = conversation(ref);
        if (c != null) return c;
        Set<String> owners = ownerConversations();
        List<Principal> ps = principals;
        if (ps != null) for (Principal pr : ps) owners.addAll(pr.conversations());
        if (owners.contains(ref)) return ref;
        if (!ref.startsWith(prefix + "-")) return null;
        String rest = ref.substring(prefix.length() + 1);
        for (String o : owners) if (rest.equals(o) || rest.startsWith(o + "-")) return o;
        return null;
    }

    // ── helpers ───────────────────────────────────────────────────────────────

    public boolean hasPendingSecret(String conversation) {
        synchronized (awaitingSecret) {
            Deque<PendingSecret> q = awaitingSecret.get(conversation);
            return q != null && !q.isEmpty();
        }
    }

    void promptSecret(String conversation, PendingSecret item) {
        surface.text(conversation, "🔐 " + item.prompt() + "\n" + text("secretNote"));
    }

    void publish(KernelEvent ev) {
        OutputStream out = bus.get();
        if (out != null) PluginBase.publishSafe(ev, out);
    }

    static String json(Object o) {
        try { return KernelEvent.MAPPER.writeValueAsString(o); } catch (Exception e) { throw new IllegalStateException(e); }
    }

    static JsonNode tree(String payload) {
        try { return payload == null ? KernelEvent.MAPPER.createObjectNode() : KernelEvent.MAPPER.readTree(payload); }
        catch (Exception e) { return KernelEvent.MAPPER.createObjectNode(); }
    }
}
