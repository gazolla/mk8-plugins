///usr/bin/env jbang "$0" "$@" ; exit $?
//JAVA 26+
//DEPS com.fasterxml.jackson.core:jackson-databind:2.17.2
//DEPS com.fasterxml.jackson.datatype:jackson-datatype-jsr310:2.17.2
//SOURCES ../../../../kernel/KernelEvent.java
//SOURCES ../../../../kernel/Log.java
//SOURCES ../../../../kernel/interceptors/plugin/PluginConfig.java
//SOURCES ../../../../kernel/interceptors/plugin/PluginBase.java
//SOURCES ../../helpers/Workspace.java
//SOURCES Household.java
//SOURCES Recados.java

import com.fasterxml.jackson.databind.JsonNode;
import java.io.OutputStream;
import java.nio.file.Path;
import java.util.*;

/**
 * FamilyPlugin — Kiwi for a household: several people, each in her own conversations.
 *
 * The family is this plugin and nothing else: no other plugin knows what a person, an admin or a
 * recado is. It keeps the registry (Household, data/family/users.json) and tells the rest of the
 * system only through generic contracts (docs/kiwi/family-f1-redesenho.md §3):
 *
 *   access.policy (event + capability) — the principals: who may call "guarded" capabilities
 *        (the kernel's AccessInterceptor applies it), who gets the system's notices, each one's
 *        accounts and sessions (the channels and the context read it). Published on start, after
 *        every change, and whenever a channel introduces itself. This plugin is the one
 *        "accessPolicy" provider of a Kiwi.
 *   channel.accounts (event, from the channels) — their session prefix and the accounts they allow
 *        by their own configuration; an account nobody holds goes to the owner (primary admin).
 *   owner.notify {to, ack} — a recado (space.notify) reaches only that person's conversations,
 *        with a "Visto" to answer: notice.ack {id, account} from the channel marks it seen and
 *        tells whoever sent it. An unseen recado is brought up again, once, when she next talks
 *        to Kiwi (chat.prompt in one of her sessions) an hour or more later. recado.list: hers.
 *
 *   person.list / person.add / person.update / person.remove / space.set / space.notify
 *   (add/update/remove/space.set are "guarded": only an admin's conversation gets them through.)
 *
 * Without this plugin, Kiwi is one owner, exactly as before.
 */
public class FamilyPlugin {

    static final String SOURCE_ID = "family";

    /** The registry; tests point it elsewhere. */
    static volatile Path file = Workspace.PROJECT_ROOT.resolve("data").resolve("family").resolve("users.json");
    static final Object LOCK = new Object();

    static volatile int expiryCheckMinutes = 15;
    static volatile OutputStream bus;
    static volatile Set<String> lastExpiredGuests = Set.of();
    static final java.util.concurrent.ScheduledExecutorService EXPIRY_TIMER =
            java.util.concurrent.Executors.newSingleThreadScheduledExecutor(Thread.ofVirtual().factory());

    public static void main(String[] args) throws Exception {
        KernelEvent.initLogging();
        Log.rawInfo("[FAMILY] Starting. registry = " + file);
        configure(PluginConfig.load("plugin.json").raw().path("config"));
        PluginBase.run("plugin.json", KernelEvent.DEFAULT_SOCKET, FamilyPlugin::handle, out -> {
            bus = out;
            EXPIRY_TIMER.scheduleWithFixedDelay(FamilyPlugin::checkExpiredGuests,
                    expiryCheckMinutes, expiryCheckMinutes, java.util.concurrent.TimeUnit.MINUTES);
        });
    }

    static void checkExpiredGuests() {
        OutputStream out = bus;
        if (out == null) return;
        try {
            synchronized (LOCK) {
                var root = Household.read(file);
                java.time.Instant now = clock.get();
                Set<String> nowExpired = new LinkedHashSet<>();
                for (JsonNode p : root.path("people"))
                    if (Household.expired(p, now)) nowExpired.add(Household.id(p));
                if (!nowExpired.equals(lastExpiredGuests)) {
                    lastExpiredGuests = Set.copyOf(nowExpired);
                    publishPolicy(out);
                    Log.rawInfo("[FAMILY] guest expiry changed, republished access.policy: " + nowExpired);
                }
            }
        } catch (Exception e) {
            Log.rawInfo("[FAMILY] expiry check failed: " + e.getMessage());
        }
    }

    /** A child's and guest's defaults from plugin.json "config". */
    static void configure(JsonNode cfg) {
        if (cfg.hasNonNull("childQuiet")) Household.childQuiet = cfg.path("childQuiet").asText();
        if (cfg.path("childDeny").isArray()) {
            List<String> d = new ArrayList<>();
            cfg.path("childDeny").forEach(t -> d.add(t.asText()));
            Household.childDeny = List.copyOf(d);
        }
        if (!cfg.path("childGuidance").asText("").isBlank()) Household.childGuidance = cfg.path("childGuidance").asText();
        if (!cfg.path("childTutorGuidance").asText("").isBlank()) Household.childTutorGuidance = cfg.path("childTutorGuidance").asText();
        if (cfg.hasNonNull("guestDefaultHours")) {
            int v = cfg.path("guestDefaultHours").asInt(-1);
            if (v <= 0) throw new IllegalArgumentException("config.guestDefaultHours must be > 0");
            Household.guestDefaultHours = v;
        }
        if (cfg.hasNonNull("guestMaxHours")) {
            int v = cfg.path("guestMaxHours").asInt(-1);
            if (v <= 0) throw new IllegalArgumentException("config.guestMaxHours must be > 0");
            Household.guestMaxHours = v;
        }
        if (cfg.path("guestDeny").isArray()) {
            List<String> d = new ArrayList<>();
            cfg.path("guestDeny").forEach(t -> d.add(t.asText()));
            Household.guestDeny = List.copyOf(d);
        }
        if (cfg.hasNonNull("expiryCheckMinutes")) {
            int v = cfg.path("expiryCheckMinutes").asInt(15);
            if (v <= 0) throw new IllegalArgumentException("config.expiryCheckMinutes must be > 0");
            expiryCheckMinutes = v;
        }
        if (cfg.path("relationAliases").isObject()) {
            Map<String, String> aliases = new LinkedHashMap<>();
            cfg.path("relationAliases").fields().forEachRemaining(e -> {
                String k = e.getKey().strip().toLowerCase(Locale.ROOT), v = e.getValue().asText("").strip().toLowerCase(Locale.ROOT);
                if (!k.isEmpty() && !v.isEmpty()) aliases.put(k, v);
            });
            Household.relationAliases = Map.copyOf(aliases);
        }
    }

    static void handle(String json, OutputStream out) throws Exception {
        Log.configure(SOURCE_ID, out);
        KernelEvent event = KernelEvent.MAPPER.readValue(json, KernelEvent.class);
        try {
            synchronized (LOCK) {
                switch (event.type()) {
                    case "plugin.ready" -> {                     // its own start; later plugins announce or ask
                        if (SOURCE_ID.equals(input(event).path("id").asText())) publishPolicy(out);
                    }
                    case "channel.accounts" -> {                 // always answered: a channel that just started needs it
                        Household.announce(file, input(event));
                        publishPolicy(out);
                    }
                    case "capability.access.policy" -> reply("capability.result", event, Map.of("result", Household.policy(Household.read(file))), out);
                    case "capability.person.list"   -> reply("capability.result", event, Map.of("result", Household.list(file, caller(event))), out);
                    case "capability.person.add"    -> changed(event, Household.add(file, input(event)), out);
                    case "capability.person.update" -> changed(event, Household.update(file, input(event)), out);
                    case "capability.person.remove" -> changed(event, Household.remove(file, input(event)), out);
                    case "capability.space.set"     -> changed(event, Household.spaceSet(file, input(event)), out);
                    case "capability.person.invite" -> reply("capability.result", event,
                            Map.of("result", Household.invite(file, input(event), clock.get(), event.sessionId())), out);
                    case "channel.join" -> join(event, out);
                    case "channel.link" -> link(event, out);
                    case "capability.space.notify"  -> {
                        Map<String, Object> n = Household.notice(file, caller(event), input(event));
                        String id = Recados.add(Recados.fileNextTo(file), (String) n.get("from"), (String) n.get("fromName"),
                                (String) n.get("to"), (String) n.get("text"), clock.get());
                        Map<String, Object> note = new LinkedHashMap<>(Map.of("to", n.get("to"), "text", n.get("text"), "icon", "💬", "ack", id));
                        if (input(event).path("voice").asBoolean(false)) note.put("voice", true);
                        PluginBase.publish(KernelEvent.withSession("owner.notify", KernelEvent.MAPPER.writeValueAsString(note),
                                SOURCE_ID, event.sessionId()), out);
                        reply("capability.result", event, Map.of("result", Map.of("sent", n.get("name"), "text", n.get("text"), "id", id)), out);
                    }
                    case "capability.recado.list" -> {
                        String me = caller(event);
                        if (me == null || me.isEmpty()) throw new IllegalStateException("this conversation belongs to nobody in the house");
                        reply("capability.result", event, Map.of("result", Map.of("recados", Recados.of(Recados.fileNextTo(file), me, 20))), out);
                    }
                    case "notice.ack" -> ack(event, out);
                    case "chat.prompt" -> remind(event, out);
                    default -> { }                               // bids are answered by PluginBase
                }
            }
        } catch (IllegalArgumentException | IllegalStateException e) {
            Log.rawInfo("[FAMILY] refused " + event.type() + ": " + e.getMessage());
            if (event.type().startsWith("capability.")) reply("capability.error", event, Map.of("reason", e.getMessage()), out);
        }
    }

    static volatile java.util.function.Supplier<java.time.Instant> clock = java.time.Instant::now;
    static { Household.clock = () -> clock.get(); }

    /** Failed /entrar tries per account in the last hour: a code is not guessed by trying. */
    static final Map<String, java.util.Deque<java.time.Instant>> tries = new java.util.HashMap<>();
    static final int MAX_TRIES = 5;

    /**
     * channel.join {account, code}, published by a channel for someone it does not let in yet. The
     * account is the publishing channel's (its source, set by the kernel): no channel speaks for another.
     */
    static void join(KernelEvent event, OutputStream out) throws Exception {
        JsonNode in = input(event);
        String channel = event.source(), who = channel + ":" + in.path("account").asText("");
        java.time.Instant now = clock.get();
        var recent = tries.computeIfAbsent(who, k -> new java.util.ArrayDeque<>());
        while (!recent.isEmpty() && recent.peekFirst().isBefore(now.minus(java.time.Duration.ofHours(1)))) recent.pollFirst();
        Map<String, Object> joined = recent.size() >= MAX_TRIES ? null : Household.join(file, channel, in, now);
        if (joined == null) {
            boolean locked = recent.size() >= MAX_TRIES;
            recent.addLast(now);
            Log.rawInfo("[FAMILY] /entrar refused for " + who + " (" + recent.size() + " in the last hour)");
            PluginBase.publish(KernelEvent.of("channel.refused", KernelEvent.MAPPER.writeValueAsString(Map.of("channel", channel,
                    "account", in.path("account").asText(""), "reason", locked ? "inviteLocked" : "inviteInvalid")), SOURCE_ID), out);
            return;
        }
        tries.remove(who);
        publishPolicy(out);                                               // she is let in: the channels hear it
        ask((String) joined.get("session"), joined.get("name") + " has just come into the house with an invite, and this is their first "
                + "conversation with you. Welcome them by name, in two or three lines, and say what they can ask you here.", out);
        ask((String) joined.get("by"), joined.get("name") + " has just come into the house with the invite (account " + joined.get("account")
                + "). Tell this person, who runs the house, in one line.", out);
        Log.rawInfo("[FAMILY] " + joined.get("joined") + " joined with an invite (" + joined.get("account") + ")");
    }

    /** What happened, for the assistant to say in that conversation, in its own words. */
    static void ask(String session, String what, OutputStream out) throws Exception {
        if (session.isBlank()) return;                                    // no conversation to say it in
        String language = java.util.Locale.getDefault().getDisplayLanguage(java.util.Locale.ENGLISH);
        PluginBase.publish(KernelEvent.withSession("chat.prompt", KernelEvent.MAPPER.writeValueAsString(Map.of("text",
                "[A note from the house's registry; nobody typed it] " + what + " Write in the language of this conversation, else in "
                + language + ". Call no tool.")), SOURCE_ID, session), out);
    }

    /** channel.link from a group (the account and the group are the publishing channel's). */
    static void link(KernelEvent event, OutputStream out) throws Exception {
        Map<String, Object> r;
        try {
            r = Household.link(file, event.source(), input(event));
        } catch (IllegalArgumentException | IllegalStateException e) {
            JsonNode who = Household.holder(Household.read(file), event.source() + ":" + input(event).path("account").asText(""));
            Log.rawInfo("[FAMILY] /espaco refused: " + e.getMessage());
            if (who != null) notify(Household.id(who), e.getMessage(), out);
            return;
        }
        if (Boolean.TRUE.equals(r.get("changed"))) publishPolicy(out);
        notify((String) r.get("to"), (String) r.get("text"), out);
    }

    /** notice.ack {id, account} from a channel: she saw the recado; whoever sent it is told. */
    static void ack(KernelEvent event, OutputStream out) throws Exception {
        JsonNode in = input(event);
        JsonNode who = Household.holder(Household.read(file), event.source() + ":" + in.path("account").asText(""));
        if (who == null) return;
        var r = Recados.ack(Recados.fileNextTo(file), in.path("id").asText(""), Household.id(who), clock.get());
        if (r == null) return;
        String from = r.path("from").asText("");
        if (!from.isEmpty() && !from.equals(Household.id(who))) {
            String text = r.path("text").asText().replaceFirst("^Recado de [^:]*: ", "");
            PluginBase.publish(KernelEvent.of("owner.notify", KernelEvent.MAPPER.writeValueAsString(Map.of("to", from,
                    "text", who.path("name").asText() + " viu seu recado: \"" + (text.length() > 60 ? text.substring(0, 60) + "…" : text) + "\"",
                    "icon", "✓")), SOURCE_ID), out);
        }
        Log.rawInfo("[FAMILY] recado " + r.path("id").asText() + " seen by " + Household.id(who));
    }

    /** chat.prompt in one of her sessions: an unseen recado of an hour or more is brought up, once. */
    static void remind(KernelEvent event, OutputStream out) throws Exception {
        if (SOURCE_ID.equals(event.source())) return;                     // its own note, nobody talked
        JsonNode who = Household.personOfSession(Household.read(file), event.sessionId());
        if (who == null) return;
        for (var r : Recados.due(Recados.fileNextTo(file), Household.id(who), clock.get()))
            PluginBase.publish(KernelEvent.of("owner.notify", KernelEvent.MAPPER.writeValueAsString(Map.of("to", Household.id(who),
                    "text", "Ainda não visto — " + r.path("text").asText(), "icon", "📬", "ack", r.path("id").asText())), SOURCE_ID), out);
    }

    /** A note to one person, in her own conversations (never a group). */
    static void notify(String to, String text, OutputStream out) throws Exception {
        PluginBase.publish(KernelEvent.of("owner.notify", KernelEvent.MAPPER.writeValueAsString(
                Map.of("to", to, "text", text, "icon", "👥")), SOURCE_ID), out);
    }

    /** After a change: the answer, then the new policy for everybody. */
    static void changed(KernelEvent event, Map<String, Object> result, OutputStream out) throws Exception {
        reply("capability.result", event, Map.of("result", result), out);
        publishPolicy(out);
    }

    static void publishPolicy(OutputStream out) throws Exception {
        PluginBase.publish(KernelEvent.of("access.policy",
                KernelEvent.MAPPER.writeValueAsString(Household.policy(Household.read(file), clock.get())), SOURCE_ID), out);
    }

    /**
     * Who asks: the id in the "principal" the kernel stamped on the request; "" when the policy
     * knows nobody in that conversation; null when there is no stamp (a plugin's own call).
     */
    static String caller(KernelEvent e) throws Exception {
        JsonNode p = KernelEvent.MAPPER.readTree(e.payload() == null ? "{}" : e.payload()).get("principal");
        return p == null || !p.isObject() ? null : p.path("id").asText("");
    }

    static JsonNode input(KernelEvent e) throws Exception {
        JsonNode p = KernelEvent.MAPPER.readTree(e.payload() == null ? "{}" : e.payload());
        return p.has("input") ? p.get("input") : p;
    }

    static void reply(String type, KernelEvent origin, Object payload, OutputStream out) throws Exception {
        PluginBase.publish(KernelEvent.withCorrelation(type, KernelEvent.MAPPER.writeValueAsString(payload),
                SOURCE_ID, origin.correlationId(), origin.sessionId()), out);
    }
}
