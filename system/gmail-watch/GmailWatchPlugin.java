///usr/bin/env jbang "$0" "$@" ; exit $?
//JAVA 26+
//DEPS com.fasterxml.jackson.core:jackson-databind:2.17.2
//DEPS com.fasterxml.jackson.datatype:jackson-datatype-jsr310:2.17.2
//SOURCES ../../../../kernel/KernelEvent.java
//SOURCES ../../../../kernel/Log.java
//SOURCES ../../../../kernel/interceptors/plugin/PluginConfig.java
//SOURCES ../../../../kernel/interceptors/plugin/PluginBase.java
//SOURCES ../../helpers/PqTls.java
//SOURCES ../../helpers/Workspace.java
//SOURCES ../../helpers/Gmail.java

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.sun.mail.gimap.GmailFolder;
import com.sun.mail.gimap.GmailMessage;
import com.sun.mail.gimap.GmailRawSearchTerm;
import jakarta.mail.*;
import java.io.OutputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.time.LocalDateTime;
import java.time.LocalTime;
import java.time.format.DateTimeFormatter;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.Supplier;

/**
 * GmailWatchPlugin — tells the owner when mail that matters arrives, the moment it arrives.
 *
 * A persistent system plugin: it keeps one IMAP IDLE connection to the owner's Gmail INBOX
 * (helpers/Gmail.java: the same vault account as tools/gmail) and, for each new message that
 * matches the notify query (default category:primary) and — unless peopleOnly is off — was
 * written by a person (no List-Unsubscribe, not a no-reply robot), publishes owner.notify with
 * the sender, subject, a one-line snippet and the id ("read it", "reply" then go to tools/gmail).
 *
 * Quiet hours and a mute hold alerts; when they end, the held ones arrive as one summary.
 * Without the vault secrets it waits quietly (one log line, a retry every few minutes); IDLE is
 * renewed every ~25 min (Gmail drops it at ~29); a lost connection comes back with backoff;
 * Ids already announced are remembered (data/gmail-watch.json), so a reconnect or a restart
 * never repeats an alert, and mail that arrived while it was down is caught up (a few, then a count).
 *
 * Capabilities (to control it from the chat):
 *   system.gmail.watch.status  {}                                  what it is doing
 *   system.gmail.watch.mute    {minutes? | until? | off?}          hold alerts for a while
 *   system.gmail.watch.config  {notifyQuery?, peopleOnly?, quietHours?, enabled?, reset?}
 */
public class GmailWatchPlugin {

    static final String SOURCE = "gmail-watch";
    static final DateTimeFormatter HM = DateTimeFormatter.ofPattern("HH:mm");

    // ══ Settings: plugin.json "config", overridden from the chat (kept in the state file) ══════

    record Settings(String notifyQuery, boolean peopleOnly, String quietHours, boolean enabled,
                    String template, int maxCatchUp, int idleRefreshMinutes, int retryMinutes) {

        static Settings of(JsonNode base, JsonNode over) {
            JsonNode b = base == null ? KernelEvent.MAPPER.createObjectNode() : base;
            JsonNode o = over == null ? KernelEvent.MAPPER.createObjectNode() : over;
            return new Settings(
                    pick(o, b, "notifyQuery").asText("category:primary"),
                    pick(o, b, "peopleOnly").asBoolean(true),
                    pick(o, b, "quietHours").asText(""),
                    pick(o, b, "enabled").asBoolean(true),
                    b.path("template").asText("📧 {from}\n{subject}\n{snippet}\n(id {id})"),
                    Math.max(1, b.path("maxCatchUp").asInt(5)),
                    Math.max(1, Math.min(28, b.path("idleRefreshMinutes").asInt(25))),
                    Math.max(1, b.path("retryMinutes").asInt(5)));
        }

        static JsonNode pick(JsonNode over, JsonNode base, String f) { return over.has(f) ? over.get(f) : base.path(f); }
    }

    /** "22:00-07:00" (crossing midnight is fine); blank = never quiet. */
    record Quiet(LocalTime from, LocalTime to) {
        static Quiet parse(String s) {
            if (s == null || s.isBlank()) return null;
            String[] p = s.strip().split("\\s*-\\s*");
            if (p.length != 2) throw new IllegalArgumentException("quietHours must look like 22:00-07:00, got '" + s + "'");
            try {
                return new Quiet(LocalTime.parse(pad(p[0])), LocalTime.parse(pad(p[1])));
            } catch (Exception e) {
                throw new IllegalArgumentException("quietHours must look like 22:00-07:00, got '" + s + "'");
            }
        }

        static String pad(String t) { return t.length() == 4 ? "0" + t : t; }

        boolean contains(LocalTime t) {
            if (from.equals(to)) return false;
            return from.isBefore(to) ? !t.isBefore(from) && t.isBefore(to) : !t.isBefore(from) || t.isBefore(to);
        }
    }

    // ══ Decisions (pure: unit-tested) ══════════════════════════════════════════════════════════

    /** A new message, as much of it as the decision needs. */
    record Candidate(String id, String from, String subject, String snippet, boolean matchesQuery, boolean fromPerson) {}

    enum Verdict { NOTIFY, HOLD, SKIP }

    static Verdict decide(Candidate c, Settings s, Set<String> seen, LocalDateTime now, LocalDateTime mutedUntil) {
        if (!c.matchesQuery() || (s.peopleOnly() && !c.fromPerson()) || seen.contains(c.id())) return Verdict.SKIP;
        return silenced(s, now, mutedUntil) ? Verdict.HOLD : Verdict.NOTIFY;
    }

    static boolean silenced(Settings s, LocalDateTime now, LocalDateTime mutedUntil) {
        if (mutedUntil != null && now.isBefore(mutedUntil)) return true;
        Quiet q = Quiet.parse(s.quietHours());
        return q != null && q.contains(now.toLocalTime());
    }

    static String format(String template, Candidate c) {
        return template.replace("{from}", c.from()).replace("{subject}", c.subject().isBlank() ? "(sem assunto)" : c.subject())
                .replace("{snippet}", c.snippet()).replace("{id}", c.id()).strip();
    }

    /** The held alerts as one message, the newest last; at most 10 lines. */
    static String summary(List<Candidate> held) {
        StringBuilder sb = new StringBuilder("📬 " + held.size() + (held.size() == 1 ? " e-mail chegou" : " e-mails chegaram")
                + " enquanto os avisos estavam em silêncio:");
        int from = Math.max(0, held.size() - 10);
        if (from > 0) sb.append("\n… e mais ").append(from).append(" antes destes");
        for (Candidate c : held.subList(from, held.size()))
            sb.append("\n• ").append(c.from()).append(" — ").append(c.subject().isBlank() ? "(sem assunto)" : c.subject())
              .append(" (id ").append(c.id()).append(")");
        return sb.toString();
    }

    /** {minutes} | {until: "18:00" or "2026-12-11T08:00"} | {off: true} → until when (null = not muted). */
    static LocalDateTime muteUntil(JsonNode in, LocalDateTime now) {
        if (in.path("off").asBoolean(false)) return null;
        String until = in.path("until").asText("").strip();
        if (!until.isEmpty()) {
            try {
                if (until.contains("T")) return LocalDateTime.parse(until);
                LocalDateTime t = now.toLocalDate().atTime(LocalTime.parse(Quiet.pad(until)));
                return t.isAfter(now) ? t : t.plusDays(1);
            } catch (Exception e) {
                throw new IllegalArgumentException("until must be HH:mm or yyyy-MM-ddTHH:mm, got '" + until + "'");
            }
        }
        int minutes = in.path("minutes").asInt(0);
        if (minutes <= 0) throw new IllegalArgumentException("give minutes (> 0), until (HH:mm) or off: true");
        return now.plusMinutes(Math.min(minutes, 60 * 24 * 14));
    }

    /** The ids already announced, newest last, bounded: enough to never repeat across reconnects. */
    static final class Seen {
        static final int MAX = 300;
        final LinkedHashSet<String> ids = new LinkedHashSet<>();

        synchronized boolean contains(String id) { return ids.contains(id); }

        synchronized void add(String id) {
            ids.remove(id);
            ids.add(id);
            while (ids.size() > MAX) ids.remove(ids.iterator().next());
        }

        synchronized List<String> list() { return List.copyOf(ids); }

        Set<String> view() {
            return new AbstractSet<>() {
                @Override public boolean contains(Object o) { return Seen.this.contains((String) o); }
                @Override public Iterator<String> iterator() { return list().iterator(); }
                @Override public int size() { return list().size(); }
            };
        }
    }

    // ══ State (data/gmail-watch.json) ══════════════════════════════════════════════════════════

    static volatile Path statePath = Workspace.PROJECT_ROOT.resolve("data").resolve("gmail-watch.json");
    static volatile Supplier<LocalDateTime> clock = LocalDateTime::now;
    static volatile JsonNode baseConfig = KernelEvent.MAPPER.createObjectNode();

    static final Object LOCK = new Object();
    static ObjectNode overrides = KernelEvent.MAPPER.createObjectNode();
    static long uidValidity = 0, lastUid = 0;
    static LocalDateTime mutedUntil = null;
    static final Seen seen = new Seen();
    static final List<Candidate> held = new ArrayList<>();

    static Settings settings() { synchronized (LOCK) { return Settings.of(baseConfig, overrides); } }

    static void load() {
        try {
            if (!Files.exists(statePath)) return;
            JsonNode s = KernelEvent.MAPPER.readTree(Files.readString(statePath));
            synchronized (LOCK) {
                if (s.path("overrides").isObject()) overrides = (ObjectNode) s.path("overrides");
                uidValidity = s.path("uidValidity").asLong(0);
                lastUid = s.path("lastUid").asLong(0);
                mutedUntil = s.hasNonNull("mutedUntil") ? LocalDateTime.parse(s.path("mutedUntil").asText()) : null;
                for (JsonNode id : s.path("seen")) seen.add(id.asText());
            }
            if (s.path("principals").isObject()) {
                s.path("principals").fields().forEachRemaining(e -> {
                    AccountWatch w = watchers.computeIfAbsent(e.getKey(), id -> new AccountWatch(id, null));
                    w.loadFrom(e.getValue());
                });
            }
        } catch (Exception e) {
            Log.rawInfo("[GMAIL-WATCH] state file unreadable, starting fresh: " + e.getMessage());
        }
    }

    static void save() {
        try {
            ObjectNode s = KernelEvent.MAPPER.createObjectNode();
            synchronized (LOCK) {
                s.set("overrides", overrides.deepCopy());
                s.put("uidValidity", uidValidity);
                s.put("lastUid", lastUid);
                if (mutedUntil != null) s.put("mutedUntil", mutedUntil.toString());
                var arr = s.putArray("seen");
                seen.list().forEach(arr::add);
            }
            if (!watchers.isEmpty()) {
                ObjectNode ps = s.putObject("principals");
                watchers.forEach((id, w) -> ps.set(id, w.toJson()));
            }
            Workspace.writeAtomic(statePath, KernelEvent.MAPPER.writerWithDefaultPrettyPrinter().writeValueAsString(s));
        } catch (Exception e) {
            Log.rawInfo("[GMAIL-WATCH] could not save state: " + e.getMessage());
        }
    }

    // ══ Telling the owner ═════════════════════════════════════════════════════════════════════

    static volatile OutputStream bus;
    static final AtomicLong alerts = new AtomicLong();
    static volatile Notifier notifier = GmailWatchPlugin::publishNotify;

    interface Notifier { void notify(String text) throws Exception; }

    static void publishNotify(String text) throws Exception {
        OutputStream out = bus;
        if (out == null) throw new IllegalStateException("not connected to the kernel");
        PluginBase.publish(KernelEvent.of("owner.notify",
                KernelEvent.MAPPER.writeValueAsString(Map.of("text", text, "icon", "📧")), SOURCE), out);
    }

    /** Decides and acts on new candidates (oldest first); returns how many were announced now. */
    static int offer(List<Candidate> fresh) {
        Settings s = settings();
        LocalDateTime now = clock.get();
        List<Candidate> notify = new ArrayList<>();
        synchronized (LOCK) {
            for (Candidate c : fresh) {
                switch (decide(c, s, seen.view(), now, mutedUntil)) {
                    case NOTIFY -> notify.add(c);
                    case HOLD -> { held.add(c); seen.add(c.id()); }
                    case SKIP -> { }
                }
            }
            if (held.size() > 50) held.subList(0, held.size() - 50).clear();
        }
        // A catch-up after downtime: the newest few one by one, the rest as one summary.
        List<Candidate> older = notify.size() > s.maxCatchUp() ? notify.subList(0, notify.size() - s.maxCatchUp()) : List.of();
        List<Candidate> newest = notify.subList(older.size(), notify.size());
        int sent = 0;
        List<Candidate> failed = new ArrayList<>();
        if (!older.isEmpty()) {
            if (say(summary(older).replace("enquanto os avisos estavam em silêncio", "enquanto eu estava desconectado")))
                older.forEach(c -> seen.add(c.id()));
            else failed.addAll(older);
        }
        for (Candidate c : newest) {
            if (say(format(s.template(), c))) { seen.add(c.id()); sent++; } else failed.add(c);
        }
        if (!failed.isEmpty()) synchronized (LOCK) {           // never lost: the next flush delivers them
            held.addAll(failed);
            failed.forEach(c -> seen.add(c.id()));
        }
        save();
        return sent;
    }

    /** Sends the held alerts as one summary once neither a mute nor quiet hours apply. */
    static boolean flushHeld() {
        List<Candidate> batch;
        synchronized (LOCK) {
            if (held.isEmpty()) return false;
            LocalDateTime now = clock.get();
            if (mutedUntil != null && !now.isBefore(mutedUntil)) mutedUntil = null;
            if (silenced(settings(), now, mutedUntil)) return false;
            batch = List.copyOf(held);
            held.clear();
        }
        if (!say(summary(batch))) { synchronized (LOCK) { held.addAll(0, batch); } return false; }
        save();
        return true;
    }

    static boolean say(String text) {
        try {
            notifier.notify(text);
            alerts.incrementAndGet();
            return true;
        } catch (Exception e) {
            Log.rawInfo("[GMAIL-WATCH] could not notify: " + e.getMessage());
            return false;
        }
    }

    // ══ The IMAP watch ════════════════════════════════════════════════════════════════════════

    static volatile String status = "starting";
    static volatile String account = null, lastError = null;
    static volatile LocalDateTime since = null;
    static volatile GmailFolder current = null;
    static final Object WAKE = new Object();

    /** Logs a status only when it changes: a missing secret is one line, not one per retry. */
    static void status(String s, String detail) {
        if (!s.equals(status)) Log.rawInfo("[GMAIL-WATCH] " + s + (detail == null ? "" : ": " + detail));
        status = s;
    }

    static void watchForever() {
        long backoff = 5;
        while (true) {
            Settings s = settings();
            if (!s.enabled()) { status("paused", "enabled=false"); sleep(Duration.ofMinutes(10)); continue; }
            Gmail.Account a;
            try {
                a = Gmail.account();
            } catch (Exception e) {
                status("waiting-secrets", e.getMessage());
                sleep(Duration.ofMinutes(s.retryMinutes()));
                continue;
            }
            Store st = null;
            try {
                st = Gmail.connect(a, Duration.ofMinutes(s.idleRefreshMinutes() + 4).toMillis());
                GmailFolder f = (GmailFolder) st.getFolder("INBOX");
                f.open(Folder.READ_ONLY);
                current = f;
                account = a.address();
                since = clock.get();
                lastError = null;
                backoff = 5;
                status("watching", a.address());
                sync(f);
                while (settings().enabled() && Objects.equals(a, accountOrNull())) {
                    ScheduledFuture<?> renew = TIMER.schedule(() -> abortIdle(f), settings().idleRefreshMinutes(), TimeUnit.MINUTES);
                    try { f.idle(true); } finally { renew.cancel(false); }
                    sync(f);
                }
            } catch (AuthenticationFailedException e) {
                lastError = "Gmail refused the login: " + e.getMessage();
                status("login-refused", "set " + Gmail.KEY_USER + " / " + Gmail.KEY_PASS + " again (an app password)");
                sleep(Duration.ofMinutes(15));
            } catch (Exception e) {
                lastError = e.getClass().getSimpleName() + ": " + e.getMessage();
                status("reconnecting", lastError);
                sleep(Duration.ofSeconds(backoff));
                backoff = Math.min(backoff * 2, 300);
            } finally {
                current = null;
                if (st != null) try { st.close(); } catch (Exception ignored) { }
            }
        }
    }

    /** The account now in the vault (null if it cannot be read): a changed account restarts the watch. */
    static Gmail.Account accountOrNull() {
        try { return Gmail.account(); } catch (Exception e) { return null; }
    }

    static final ScheduledExecutorService TIMER = Executors.newSingleThreadScheduledExecutor(Thread.ofVirtual().factory());

    /** Ends the current IDLE: any command on the folder makes javamail send DONE first. */
    static void abortIdle(GmailFolder f) {
        try { f.doCommand(p -> { p.simpleCommand("NOOP", null); return null; }); } catch (Exception ignored) { }
    }

    /** New messages since the last one seen (UID order), decided and announced. */
    static void sync(GmailFolder f) throws Exception {
        long validity = f.getUIDValidity();
        int count = f.getMessageCount();
        long newest = count == 0 ? 0 : f.getUID(f.getMessage(count));
        long from;
        synchronized (LOCK) {
            if (validity != uidValidity || lastUid == 0) {        // first run, or Gmail renumbered: start from now
                uidValidity = validity;
                lastUid = newest;
                save();
                return;
            }
            if (newest <= lastUid) return;
            from = lastUid + 1;
        }
        Message[] fresh = Arrays.stream(f.getMessagesByUID(from, UIDFolder.LASTUID))
                .filter(m -> uid(f, m) >= from).toArray(Message[]::new);
        if (fresh.length == 0) return;
        FetchProfile fp = new FetchProfile();
        fp.add(FetchProfile.Item.ENVELOPE);
        fp.add(GmailFolder.FetchProfileItem.MSGID);
        fp.add(UIDFolder.FetchProfileItem.UID);
        fp.add("List-Unsubscribe");
        f.fetch(fresh, fp);
        Set<Message> matching = new HashSet<>(Arrays.asList(f.search(new GmailRawSearchTerm(settings().notifyQuery()), fresh)));
        boolean peopleOnly = settings().peopleOnly();
        List<Candidate> candidates = new ArrayList<>();
        for (Message m : fresh) {
            boolean match = matching.contains(m), person = Gmail.fromPerson(m);
            boolean wanted = match && (!peopleOnly || person);
            String snippet = wanted ? Gmail.snippet(Gmail.content(m).text) : "";   // the body only for what is announced
            candidates.add(new Candidate(Gmail.hex(((GmailMessage) m).getMsgId()), Gmail.addressList(m.getFrom()),
                    m.getSubject() == null ? "" : m.getSubject(), snippet, match, person));
        }
        offer(candidates);
        synchronized (LOCK) { lastUid = Math.max(lastUid, uid(f, fresh[fresh.length - 1])); }
        save();
    }

    static long uid(UIDFolder f, Message m) {
        try { return f.getUID(m); } catch (MessagingException e) { return 0; }
    }

    static void sleep(Duration d) {
        synchronized (WAKE) {
            try { WAKE.wait(d.toMillis()); } catch (InterruptedException e) { Thread.currentThread().interrupt(); }
        }
    }

    /** Ends a wait or an IDLE at once (a setting changed). */
    static void wake() {
        synchronized (WAKE) { WAKE.notifyAll(); }
        GmailFolder f = current;
        if (f != null) Thread.ofVirtual().start(() -> abortIdle(f));
    }

    // ══ Capabilities ══════════════════════════════════════════════════════════════════════════

    static Object statusOf(JsonNode in) {
        Settings s = settings();
        Map<String, Object> r = new LinkedHashMap<>();
        r.put("status", status);
        if (account != null) r.put("account", account);
        if (since != null) r.put("watchingSince", since.withNano(0).toString());
        r.put("alertsSent", alerts.get());
        synchronized (LOCK) {
            r.put("held", held.size());
            if (mutedUntil != null && clock.get().isBefore(mutedUntil)) r.put("mutedUntil", mutedUntil.withNano(0).toString());
        }
        r.put("notifyQuery", s.notifyQuery());
        r.put("peopleOnly", s.peopleOnly());
        r.put("quietHours", s.quietHours().isBlank() ? "off" : s.quietHours());
        r.put("silencedNow", silenced(s, clock.get(), mutedUntil));
        r.put("enabled", s.enabled());
        if (lastError != null) r.put("lastError", lastError);
        return r;
    }

    static Object mute(JsonNode in) {
        LocalDateTime until = muteUntil(in, clock.get());
        synchronized (LOCK) { mutedUntil = until; }
        save();
        if (until == null) { flushHeld(); return "avisos de e-mail religados"; }
        return "avisos de e-mail em silêncio até " + (until.toLocalDate().equals(clock.get().toLocalDate())
                ? HM.format(until) : until.withNano(0).toString().replace('T', ' ')) + "; o que chegar vem num resumo depois";
    }

    static Object configure(JsonNode in) {
        boolean changed = false;
        synchronized (LOCK) {
            if (in.path("reset").asBoolean(false)) { overrides = KernelEvent.MAPPER.createObjectNode(); changed = true; }
            if (in.hasNonNull("notifyQuery")) {
                String q = in.path("notifyQuery").asText("").strip();
                if (q.isEmpty() || q.length() > 300) throw new IllegalArgumentException("notifyQuery must be a Gmail search of 1-300 characters");
                overrides.put("notifyQuery", q);
                changed = true;
            }
            if (in.hasNonNull("quietHours")) {
                String q = in.path("quietHours").asText("").strip();
                if (q.equalsIgnoreCase("off")) q = "";
                Quiet.parse(q);                                   // validate
                overrides.put("quietHours", q);
                changed = true;
            }
            if (in.hasNonNull("peopleOnly")) { overrides.put("peopleOnly", in.path("peopleOnly").asBoolean()); changed = true; }
            if (in.hasNonNull("enabled")) { overrides.put("enabled", in.path("enabled").asBoolean()); changed = true; }
        }
        if (changed) { save(); wake(); }
        return statusOf(in);
    }

    static final Map<String, java.util.function.Function<JsonNode, Object>> ROUTES = Map.of(
            "capability.system.gmail.watch.status", GmailWatchPlugin::statusOf,
            "capability.system.gmail.watch.mute",   GmailWatchPlugin::mute,
            "capability.system.gmail.watch.config", GmailWatchPlugin::configure);

    // ══ Multi-user watchers (per-principal when access.policy is active) ══════════════════════

    static volatile String primaryId = null;
    static final ConcurrentHashMap<String, AccountWatch> watchers = new ConcurrentHashMap<>();
    static volatile java.util.function.BiConsumer<String, String> targetNotifier = null;

    static int maxWatchers() {
        int m = baseConfig.path("maxWatchers").asInt(10);
        if (m <= 0) throw new IllegalArgumentException("config.maxWatchers must be > 0");
        return m;
    }

    static void publishNotifyTo(String to, String text) throws Exception {
        var hook = targetNotifier;
        if (hook != null) { hook.accept(to, text); return; }
        OutputStream out = bus;
        if (out == null) throw new IllegalStateException("not connected to the kernel");
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("to", to);
        body.put("text", text);
        body.put("icon", "📧");
        PluginBase.publish(KernelEvent.of("owner.notify", KernelEvent.MAPPER.writeValueAsString(body), SOURCE), out);
    }

    static void applyPolicy(JsonNode policy) {
        if (policy == null || !policy.path("principals").isArray()) return;
        int limit = Math.max(0, maxWatchers() - 1);
        Set<String> active = new LinkedHashSet<>();
        for (JsonNode p : policy.path("principals")) {
            String id = p.path("id").asText("");
            if (id.isBlank()) continue;
            if (p.path("primary").asBoolean(false)) { primaryId = id; continue; }
            String firstSession = null;
            for (JsonNode s : p.path("sessions")) {
                String sv = s.asText("");
                if (!sv.isBlank() && !sv.contains(":")) { firstSession = sv; break; }
            }
            if (firstSession == null) continue;
            if (active.size() >= limit) break;
            active.add(id);
            String sess = firstSession;
            AccountWatch w = watchers.computeIfAbsent(id, k -> new AccountWatch(k, sess));
            w.sessionId = sess;
            w.stopped = false;
            if (started.get()) w.ensureStarted();
            w.wake();
        }
        for (var e : List.copyOf(watchers.entrySet())) {
            if (!active.contains(e.getKey())) {
                e.getValue().stop();
                watchers.remove(e.getKey());
            }
        }
    }

    static void flushAllHeld() {
        flushHeld();
        watchers.values().forEach(AccountWatch::flushHeld);
    }

    static final class AccountWatch {
        final String principalId;
        volatile String sessionId;
        volatile boolean stopped = false;
        final AtomicBoolean running = new AtomicBoolean();
        final Object lock = new Object(), wake = new Object();
        ObjectNode overrides = KernelEvent.MAPPER.createObjectNode();
        long uidValidity = 0, lastUid = 0;
        LocalDateTime mutedUntil = null;
        final Seen seen = new Seen();
        final List<Candidate> held = new ArrayList<>();
        final AtomicLong alerts = new AtomicLong();
        volatile String status = "waiting-secrets", account = null, lastError = null;
        volatile LocalDateTime since = null;
        volatile GmailFolder current = null;

        AccountWatch(String principalId, String sessionId) {
            this.principalId = principalId;
            this.sessionId = sessionId;
        }

        Settings settings() { synchronized (lock) { return Settings.of(baseConfig, overrides); } }

        void loadFrom(JsonNode s) {
            synchronized (lock) {
                if (s.path("overrides").isObject()) overrides = (ObjectNode) s.path("overrides");
                uidValidity = s.path("uidValidity").asLong(0);
                lastUid = s.path("lastUid").asLong(0);
                mutedUntil = s.hasNonNull("mutedUntil") ? LocalDateTime.parse(s.path("mutedUntil").asText()) : null;
                for (JsonNode id : s.path("seen")) seen.add(id.asText());
            }
        }

        ObjectNode toJson() {
            ObjectNode s = KernelEvent.MAPPER.createObjectNode();
            synchronized (lock) {
                s.set("overrides", overrides.deepCopy());
                s.put("uidValidity", uidValidity);
                s.put("lastUid", lastUid);
                if (mutedUntil != null) s.put("mutedUntil", mutedUntil.toString());
                var arr = s.putArray("seen");
                seen.list().forEach(arr::add);
            }
            return s;
        }

        void ensureStarted() {
            if (running.compareAndSet(false, true))
                Thread.ofVirtual().name("gmail-watch-" + principalId).start(this::watchForever);
        }

        void stop() { stopped = true; wake(); }

        void status(String s, String detail) {
            if (!s.equals(status)) Log.rawInfo("[GMAIL-WATCH:" + principalId + "] " + s + (detail == null ? "" : ": " + detail));
            status = s;
        }

        boolean say(String text) {
            try { publishNotifyTo(principalId, text); alerts.incrementAndGet(); return true; }
            catch (Exception e) { Log.rawInfo("[GMAIL-WATCH:" + principalId + "] could not notify: " + e.getMessage()); return false; }
        }

        int offer(List<Candidate> fresh) {
            Settings s = settings();
            LocalDateTime now = clock.get();
            List<Candidate> notify = new ArrayList<>();
            synchronized (lock) {
                for (Candidate c : fresh) {
                    switch (decide(c, s, seen.view(), now, mutedUntil)) {
                        case NOTIFY -> notify.add(c);
                        case HOLD -> { held.add(c); seen.add(c.id()); }
                        case SKIP -> { }
                    }
                }
                if (held.size() > 50) held.subList(0, held.size() - 50).clear();
            }
            List<Candidate> older = notify.size() > s.maxCatchUp() ? notify.subList(0, notify.size() - s.maxCatchUp()) : List.of();
            List<Candidate> newest = notify.subList(older.size(), notify.size());
            int sent = 0;
            List<Candidate> failed = new ArrayList<>();
            if (!older.isEmpty()) {
                if (say(summary(older).replace("enquanto os avisos estavam em silêncio", "enquanto eu estava desconectado")))
                    older.forEach(c -> seen.add(c.id()));
                else failed.addAll(older);
            }
            for (Candidate c : newest) {
                if (say(format(s.template(), c))) { seen.add(c.id()); sent++; } else failed.add(c);
            }
            if (!failed.isEmpty()) synchronized (lock) { held.addAll(failed); failed.forEach(c -> seen.add(c.id())); }
            save();
            return sent;
        }

        boolean flushHeld() {
            List<Candidate> batch;
            synchronized (lock) {
                if (held.isEmpty()) return false;
                LocalDateTime now = clock.get();
                if (mutedUntil != null && !now.isBefore(mutedUntil)) mutedUntil = null;
                if (silenced(settings(), now, mutedUntil)) return false;
                batch = List.copyOf(held);
                held.clear();
            }
            if (!say(summary(batch))) { synchronized (lock) { held.addAll(0, batch); } return false; }
            save();
            return true;
        }

        void watchForever() {
            long backoff = 5;
            try {
                while (!stopped) {
                    Settings s = settings();
                    if (!s.enabled()) { status("paused", "enabled=false"); sleepLocal(Duration.ofMinutes(10)); continue; }
                    String sess = sessionId;
                    if (sess == null || sess.isBlank()) { status("waiting-secrets", "no private session yet"); sleepLocal(Duration.ofMinutes(s.retryMinutes())); continue; }
                    Gmail.Account a;
                    try { a = Gmail.account(sess); }
                    catch (Exception e) { status("waiting-secrets", e.getMessage()); sleepLocal(Duration.ofMinutes(s.retryMinutes())); continue; }
                    Store st = null;
                    try {
                        st = Gmail.connect(a, Duration.ofMinutes(s.idleRefreshMinutes() + 4).toMillis());
                        GmailFolder f = (GmailFolder) st.getFolder("INBOX");
                        f.open(Folder.READ_ONLY);
                        current = f; account = a.address(); since = clock.get(); lastError = null; backoff = 5;
                        status("watching", a.address());
                        syncFolder(f);
                        while (!stopped && settings().enabled() && Objects.equals(a, accountOrNullLocal(sess))) {
                            ScheduledFuture<?> renew = TIMER.schedule(() -> abortIdle(f), settings().idleRefreshMinutes(), TimeUnit.MINUTES);
                            try { f.idle(true); } finally { renew.cancel(false); }
                            syncFolder(f);
                        }
                    } catch (AuthenticationFailedException e) {
                        lastError = "Gmail refused the login: " + e.getMessage();
                        status("login-refused", lastError);
                        sleepLocal(Duration.ofMinutes(15));
                    } catch (Exception e) {
                        lastError = e.getClass().getSimpleName() + ": " + e.getMessage();
                        status("reconnecting", lastError);
                        sleepLocal(Duration.ofSeconds(backoff));
                        backoff = Math.min(backoff * 2, 300);
                    } finally {
                        current = null;
                        if (st != null) try { st.close(); } catch (Exception ignored) { }
                    }
                }
            } finally { running.set(false); }
        }

        Gmail.Account accountOrNullLocal(String sess) {
            try { return Gmail.account(sess); } catch (Exception e) { return null; }
        }

        void syncFolder(GmailFolder f) throws Exception {
            long validity = f.getUIDValidity();
            int count = f.getMessageCount();
            long newest = count == 0 ? 0 : f.getUID(f.getMessage(count));
            long from;
            synchronized (lock) {
                if (validity != uidValidity || lastUid == 0) { uidValidity = validity; lastUid = newest; save(); return; }
                if (newest <= lastUid) return;
                from = lastUid + 1;
            }
            Message[] fresh = Arrays.stream(f.getMessagesByUID(from, UIDFolder.LASTUID))
                    .filter(m -> uid(f, m) >= from).toArray(Message[]::new);
            if (fresh.length == 0) return;
            FetchProfile fp = new FetchProfile();
            fp.add(FetchProfile.Item.ENVELOPE);
            fp.add(GmailFolder.FetchProfileItem.MSGID);
            fp.add(UIDFolder.FetchProfileItem.UID);
            fp.add("List-Unsubscribe");
            f.fetch(fresh, fp);
            Set<Message> matching = new HashSet<>(Arrays.asList(f.search(new GmailRawSearchTerm(settings().notifyQuery()), fresh)));
            boolean peopleOnly = settings().peopleOnly();
            List<Candidate> candidates = new ArrayList<>();
            for (Message m : fresh) {
                boolean match = matching.contains(m), person = Gmail.fromPerson(m);
                boolean wanted = match && (!peopleOnly || person);
                String snippet = wanted ? Gmail.snippet(Gmail.content(m).text) : "";
                candidates.add(new Candidate(Gmail.hex(((GmailMessage) m).getMsgId()), Gmail.addressList(m.getFrom()),
                        m.getSubject() == null ? "" : m.getSubject(), snippet, match, person));
            }
            offer(candidates);
            synchronized (lock) { lastUid = Math.max(lastUid, uid(f, fresh[fresh.length - 1])); }
            save();
        }

        void sleepLocal(Duration d) {
            synchronized (wake) {
                try { wake.wait(d.toMillis()); } catch (InterruptedException e) { Thread.currentThread().interrupt(); }
            }
        }

        void wake() {
            synchronized (wake) { wake.notifyAll(); }
            GmailFolder f = current;
            if (f != null) Thread.ofVirtual().start(() -> abortIdle(f));
        }

        Object statusOf() {
            Settings s = settings();
            Map<String, Object> r = new LinkedHashMap<>();
            r.put("principal", principalId);
            r.put("status", status);
            if (account != null) r.put("account", account);
            if (since != null) r.put("watchingSince", since.withNano(0).toString());
            r.put("alertsSent", alerts.get());
            synchronized (lock) {
                r.put("held", held.size());
                if (mutedUntil != null && clock.get().isBefore(mutedUntil)) r.put("mutedUntil", mutedUntil.withNano(0).toString());
            }
            r.put("notifyQuery", s.notifyQuery());
            r.put("peopleOnly", s.peopleOnly());
            r.put("quietHours", s.quietHours().isBlank() ? "off" : s.quietHours());
            r.put("silencedNow", silenced(s, clock.get(), mutedUntil));
            r.put("enabled", s.enabled());
            if (lastError != null) r.put("lastError", lastError);
            return r;
        }

        Object mute(JsonNode in) {
            LocalDateTime until = muteUntil(in, clock.get());
            synchronized (lock) { mutedUntil = until; }
            save();
            if (until == null) { flushHeld(); return "avisos de e-mail religados"; }
            return "avisos de e-mail em silêncio até " + (until.toLocalDate().equals(clock.get().toLocalDate())
                    ? HM.format(until) : until.withNano(0).toString().replace('T', ' ')) + "; o que chegar vem num resumo depois";
        }

        Object configure(JsonNode in) {
            boolean changed = false;
            synchronized (lock) {
                if (in.path("reset").asBoolean(false)) { overrides = KernelEvent.MAPPER.createObjectNode(); changed = true; }
                if (in.hasNonNull("notifyQuery")) {
                    String q = in.path("notifyQuery").asText("").strip();
                    if (q.isEmpty() || q.length() > 300) throw new IllegalArgumentException("notifyQuery must be a Gmail search of 1-300 characters");
                    overrides.put("notifyQuery", q);
                    changed = true;
                }
                if (in.hasNonNull("quietHours")) {
                    String q = in.path("quietHours").asText("").strip();
                    if (q.equalsIgnoreCase("off")) q = "";
                    Quiet.parse(q);
                    overrides.put("quietHours", q);
                    changed = true;
                }
                if (in.hasNonNull("peopleOnly")) { overrides.put("peopleOnly", in.path("peopleOnly").asBoolean()); changed = true; }
                if (in.hasNonNull("enabled")) { overrides.put("enabled", in.path("enabled").asBoolean()); changed = true; }
            }
            if (changed) { save(); wake(); }
            return statusOf();
        }
    }

    static void handle(String json, OutputStream out) throws Exception {
        KernelEvent event = KernelEvent.MAPPER.readValue(json, KernelEvent.class);
        if ("access.policy".equals(event.type())) {
            applyPolicy(KernelEvent.MAPPER.readTree(event.payload()));
            return;
        }
        var h = ROUTES.get(event.type());
        if (h == null) return;
        String type, body;
        try {
            JsonNode payload = KernelEvent.MAPPER.readTree(event.payload());
            JsonNode in = payload.path("input");
            JsonNode principal = payload.get("principal");
            String pid = principal != null && principal.isObject() ? principal.path("id").asText("") : "";
            boolean isPrimary = pid.isBlank() || (principal != null && principal.path("primary").asBoolean(false))
                    || (primaryId != null && primaryId.equals(pid));
            Object r;
            if (isPrimary) {
                r = h.apply(in);
            } else {
                String sess = event.sessionId() != null && !event.sessionId().contains(":") ? event.sessionId() : null;
                AccountWatch w = watchers.computeIfAbsent(pid, k -> new AccountWatch(k, sess));
                if (w.sessionId == null && sess != null) { w.sessionId = sess; w.wake(); }
                r = switch (event.type()) {
                    case "capability.system.gmail.watch.status" -> w.statusOf();
                    case "capability.system.gmail.watch.mute"   -> w.mute(in);
                    case "capability.system.gmail.watch.config" -> w.configure(in);
                    default -> throw new IllegalArgumentException("unknown capability " + event.type());
                };
            }
            type = "capability.result";
            body = KernelEvent.MAPPER.writeValueAsString(Map.of("result", r));
        } catch (Exception e) {
            type = "capability.error";
            body = KernelEvent.MAPPER.writeValueAsString(Map.of("reason", "gmail-watch: " + e.getMessage()));
        }
        PluginBase.publish(KernelEvent.withCorrelation(type, body, SOURCE, event.correlationId(), event.sessionId()), out);
    }

    static final AtomicBoolean started = new AtomicBoolean();

    public static void main(String[] args) throws Exception {
        PqTls.enable();
        KernelEvent.initLogging();
        baseConfig = PluginConfig.load("plugin.json").raw().path("config");
        maxWatchers();
        load();
        PluginBase.run("plugin.json", KernelEvent.DEFAULT_SOCKET, GmailWatchPlugin::handle, out -> {
            bus = out;
            if (!started.compareAndSet(false, true)) { flushAllHeld(); return; }
            Thread.ofVirtual().name("gmail-watch").start(GmailWatchPlugin::watchForever);
            watchers.values().forEach(AccountWatch::ensureStarted);
            TIMER.scheduleWithFixedDelay(GmailWatchPlugin::flushAllHeld, 1, 1, TimeUnit.MINUTES);
        });
    }
}
