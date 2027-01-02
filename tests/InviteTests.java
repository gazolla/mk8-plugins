///usr/bin/env jbang "$0" "$@" ; exit $?
//JAVA 26+
//SOURCES ../system/telegram/TelegramPlugin.java
//SOURCES ../system/discord/DiscordPlugin.java
//SOURCES ../system/family/FamilyPlugin.java

import com.fasterxml.jackson.databind.JsonNode;
import com.sun.net.httpserver.HttpServer;
import java.io.*;
import java.net.*;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.time.*;
import java.util.*;
import java.util.concurrent.*;

/**
 * InviteTests — the whole way of an invite, in each channel: the message as the chat service
 * delivers it, the channel, the real family, and back to that person's screen. The chat services
 * are a local fake, and so is the assistant: it answers whatever prompt it gets in the prompt's own
 * session. Runs inside an MK8 staging app (scripts/Test.java), with no kernel.
 */
public class InviteTests {

    static int passed = 0, failed = 0;

    static void check(String name, boolean ok, Object got) {
        if (ok) { passed++; System.out.println("  PASS  " + name); }
        else { failed++; System.out.println("  FAIL  " + name + ": " + got); }
    }

    static JsonNode json(String s) throws Exception { return KernelEvent.MAPPER.readTree(s); }

    static JsonNode config(String plugin) throws Exception {
        return json(Files.readString(Path.of(System.getProperty("user.dir")).resolve("system/" + plugin + "/plugin.json"))).path("config");
    }

    static List<KernelEvent> events(ByteArrayOutputStream out) throws Exception {
        List<KernelEvent> list = new ArrayList<>();
        var in = new ByteArrayInputStream(out.toByteArray());
        for (String f; (f = KernelEvent.readFrame(in)) != null; ) list.add(KernelEvent.MAPPER.readValue(f, KernelEvent.class));
        out.reset();
        return list;
    }

    /** What reached each person: "<chat> <text>". */
    static final List<String> shown = new CopyOnWriteArrayList<>();
    static final ByteArrayOutputStream bus = new ByteArrayOutputStream();
    static final List<KernelEvent> prompts = new ArrayList<>();
    static final ByteArrayOutputStream logged = new ByteArrayOutputStream();
    static Path home;
    static Instant now = Instant.parse("2026-12-28T12:00:00Z");
    static boolean withFamily;

    /** Both services on one port: a Telegram method, or a Discord message in the DM "D<user>". */
    static void serve() throws Exception {
        HttpServer s = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        s.createContext("/", ex -> {
            String path = ex.getRequestURI().getPath(), body = new String(ex.getRequestBody().readAllBytes(), StandardCharsets.UTF_8), reply = "{\"ok\":true,\"result\":true,\"id\":\"1\"}";
            if (path.endsWith("/sendMessage") || path.endsWith("/editMessageText")) {
                Map<String, String> form = new HashMap<>();
                for (String p : body.split("&")) { int i = p.indexOf('='); if (i > 0) form.put(p.substring(0, i), URLDecoder.decode(p.substring(i + 1), StandardCharsets.UTF_8)); }
                shown.add(form.get("chat_id") + " " + form.get("text"));
                reply = "{\"ok\":true,\"result\":{\"message_id\":9,\"date\":0,\"chat\":{\"id\":1,\"type\":\"private\"},\"text\":\"x\"}}";
            } else if (path.contains("/channels/D") && path.contains("/messages") && !path.contains("/reactions/") && body.startsWith("{"))
                shown.add(path.replaceAll(".*/channels/D(\\d+)/.*", "$1") + " " + KernelEvent.MAPPER.readTree(body).path("content").asText());
            byte[] b = reply.getBytes(StandardCharsets.UTF_8);
            ex.getResponseHeaders().add("Content-Type", "application/json");
            ex.sendResponseHeaders(200, b.length); ex.getResponseBody().write(b); ex.close();
        });
        s.setExecutor(Executors.newVirtualThreadPerTaskExecutor());
        s.start();
        String base = "http://127.0.0.1:" + s.getAddress().getPort();
        TelegramPlugin.apiUrl = base + "/bot";
        DiscordPlugin.rest = new DiscordRest(base, () -> "T");
    }

    /** A Kiwi just started: the channel, and the house where 42 is the owner. */
    static void start(String channel, boolean family) throws Exception {
        withFamily = family;
        shown.clear(); prompts.clear(); bus.reset(); logged.reset();
        home = Files.createTempDirectory("invite");
        FamilyPlugin.file = home.resolve("users.json");
        FamilyPlugin.tries.clear();
        FamilyPlugin.clock = () -> now;
        restart(channel);
    }

    /** The channel starts again: it remembers no conversation, only who is linked. */
    static void restart(String channel) throws Exception {
        if (channel.equals("telegram")) {
            TelegramPlugin.configure(config("telegram")); speak(true);
            TelegramPlugin.statePath = home.resolve("telegram.json");
            TelegramPlugin.st.paired.clear(); TelegramPlugin.st.paired.add("42");
            TelegramPlugin.toldStranger.clear();
            TelegramPlugin.bot = TelegramPlugin.newBot("T"); TelegramPlugin.botUsername = "KiwiTestBot"; TelegramPlugin.state = "connected";
            TelegramPlugin.globalOut = bus;
            TelegramPlugin.channel = null;                                        // nothing kept from before
            TelegramPlugin.channel = TelegramPlugin.newChannel();
        } else {
            DiscordPlugin.configure(config("discord")); speak(true);
            DiscordPlugin.statePath = home.resolve("discord.json");
            DiscordPlugin.st.paired.clear(); DiscordPlugin.st.paired.add("42");
            DiscordPlugin.strangerToldAt.clear(); DiscordPlugin.live.clear();
            DiscordPlugin.token = "T"; DiscordPlugin.botId = "BOT"; DiscordPlugin.botName = "Kiwi"; DiscordPlugin.appId = "APP";
            for (String u : List.of("42", "99", "55", "66", "44")) DiscordPlugin.st.dm.put(u, "D" + u);
            DiscordPlugin.bus = bus;
            DiscordPlugin.channel = null;                                        // nothing kept from before
            DiscordPlugin.channel = DiscordPlugin.newChannel();
        }
        channel(channel).announce();
        deliver(channel);
    }

    static Channel channel(String c) { return c.equals("telegram") ? TelegramPlugin.channel : DiscordPlugin.channel; }

    /** What the bus does: each event to the family, to the channel, and a prompt to the assistant. */
    static void deliver(String channel) throws Exception {
        for (var pending = new ArrayDeque<>(events(bus)); !pending.isEmpty(); pending.addAll(events(bus))) {
            KernelEvent ev = pending.poll();
            if (withFamily && !ev.source().equals("family")) {
                var out = new ByteArrayOutputStream();
                FamilyPlugin.handle(KernelEvent.MAPPER.writeValueAsString(ev), out);
                pending.addAll(events(out));
            }
            channel(channel).handle(ev);                                        // its own too: the kernel leaves nobody out
            if (ev.type().equals("chat.prompt")) {
                prompts.add(ev);
                pending.add(KernelEvent.withSession("chat.response", "{\"response\":\"LLM em " + ev.sessionId() + "\"}", "assistant", ev.sessionId()));
            }
        }
        Thread.sleep(150);                                                      // the screens are written behind
    }

    /** What {@code user} types, as the service delivers it. */
    static void types(String channel, String user, String text) throws Exception {
        PrintStream out = System.out;
        System.setOut(new PrintStream(new TeeStream(out), true, StandardCharsets.UTF_8));
        try {
            String said = KernelEvent.MAPPER.writeValueAsString(text);
            if (channel.equals("telegram"))
                TelegramPlugin.handleUpdate(com.pengrad.telegrambot.utility.BotUtils.parseUpdate("{\"update_id\":1,\"message\":{\"message_id\":5,\"date\":0,\"chat\":{\"id\":" + user
                        + ",\"type\":\"private\"},\"from\":{\"id\":" + user + ",\"is_bot\":false,\"first_name\":\"X\"},\"text\":" + said + "}}"));
            else {
                DiscordPlugin.onMessage(json("{\"id\":\"5\",\"channel_id\":\"D" + user + "\",\"author\":{\"id\":\"" + user + "\",\"username\":\"x\"},\"content\":" + said + "}"));
                for (int i = 0; i < 500 && !DiscordPlugin.queues.isEmpty(); i++) Thread.sleep(20);      // until it is dealt with
            }
        } finally { System.setOut(out); }
        deliver(channel);
    }

    /** The log, copied aside. */
    static final class TeeStream extends FilterOutputStream {
        TeeStream(OutputStream o) { super(o); }
        @Override public void write(int b) throws IOException { out.write(b); logged.write(b); }
        @Override public void write(byte[] b, int off, int len) throws IOException { out.write(b, off, len); logged.write(b, off, len); }
    }

    static List<String> to(String user) { return shown.stream().filter(s -> s.startsWith(user + " ") && !s.contains("\n-# ")).map(s -> s.substring(user.length() + 1)).toList(); }

    static String invite(String channel, String name, String session) throws Exception {
        var out = new ByteArrayOutputStream();
        FamilyPlugin.handle(KernelEvent.MAPPER.writeValueAsString(KernelEvent.withCorrelation("capability.person.invite",
                "{\"input\":{\"name\":\"" + name + "\"}}", "assistant", "c1", session)), out);
        for (KernelEvent e : events(out)) if (e.type().equals("capability.result")) return json(e.payload()).path("result").path("code").asText();
        throw new AssertionError("no code");
    }

    /** person.<op> asked by the owner, and the policy that follows. */
    static void person(String channel, String op, String input, String session) throws Exception {
        var out = new ByteArrayOutputStream();
        FamilyPlugin.handle(KernelEvent.MAPPER.writeValueAsString(KernelEvent.withCorrelation("capability.person." + op,
                "{\"input\":" + input + "}", "assistant", "c2", session)), out);
        for (KernelEvent e : events(out)) channel(channel).handle(e);
    }

    /** What only whoever runs the house may see: an approval waiting, and a problem of a plugin's. */
    static void notices(String channel) throws Exception {
        channel(channel).handle(KernelEvent.of("owner.notify", "{\"text\":\"aprovação pendente\"}", "budget"));
        channel(channel).handle(KernelEvent.of("system.error", "{\"source\":\"x\",\"message\":\"falhou\"}", "x"));
        Thread.sleep(300);
    }

    static String text(String plugin, String key, String user) throws Exception {
        return config(plugin).path("texts").path("pt").path(key).asText("(no text)").replace("{id}", user);
    }

    /** An account linked with the code: told at once by the channel, welcomed by the assistant. */
    static void linking(String c, boolean pt) throws Exception {
        String p = c.equals("telegram") ? "tg-" : "dc-", lang = pt ? " (pt)" : " (en)", name = c.equals("telegram") ? "X" : "x";
        for (boolean family : new boolean[]{false, true}) {
            start(c, family);
            speak(pt);
            types(c, "99", "/pair 000000");
            check("a wrong code: one line" + lang, to("99").equals(List.of(line(c, pt, "badCode", "99", name))) && prompts.isEmpty(), shown);
            shown.clear();
            types(c, "99", "/pair " + (c.equals("telegram") ? TelegramPlugin.ensureCode(true) : DiscordPlugin.ensureCode(true)));
            String linked = line(c, pt, "linked", "99", name);
            check("the right one: told by the channel, then welcomed by the assistant, no card" + lang, to("99").equals(List.of(linked, "LLM em " + p + "99")), shown);
            check("  … who gets one note, in the channel's language" + lang, prompts.size() == 1 && prompts.getFirst().payload().contains("A note from the channel")
                    && prompts.getFirst().payload().contains(pt ? "Portuguese" : "English") && prompts.getFirst().payload().contains("/help"), prompts);
            shown.clear(); prompts.clear();
            if (c.equals("telegram")) TelegramPlugin.ensureCode(true); else DiscordPlugin.ensureCode(true);
            for (int i = 0; i < 5; i++) types(c, "55", "/pair 00000" + i);
            check("5 wrong codes: cancelled, and said so" + lang, to("55").size() == 5 && to("55").getLast().equals(line(c, pt, "codeLocked", "55", name)) && prompts.isEmpty(), shown);
        }
    }

    static void speak(boolean pt) {
        for (String f : List.of("TelegramPlugin.pt", "DiscordText.language")) try {          // before, each channel kept its own
            var field = Class.forName(f.split("\\.")[0]).getDeclaredField(f.split("\\.")[1]);
            field.set(null, field.getType() == boolean.class ? pt : pt ? "pt" : "en");
        } catch (ReflectiveOperationException none) { /* the channel's is the only one */ }
        Channel.pt = pt;
    }

    static String line(String plugin, boolean pt, String key, String user, String name) throws Exception {
        return config(plugin).path("texts").path(pt ? "pt" : "en").path(key).asText("(no text)").replace("{id}", user).replace("{name}", name);
    }

    public static void main(String[] args) throws Exception {
        Log.configure("TEST", null);
        serve();
        for (String c : List.of("telegram", "discord")) for (boolean pt : new boolean[]{true, false}) linking(c, pt);
        for (String c : List.of("telegram", "discord")) {
            String p = c.equals("telegram") ? "tg-" : "dc-";
            System.out.println("— " + c);
            start(c, true);
            String code = invite(c, "Bia", p + "42-ab12");
            types(c, "99", "oi");
            check("not in yet: one line, and nobody is asked", to("99").equals(List.of(text(c, "stranger", "99"))) && prompts.isEmpty(), shown);
            check("  … and it is in the log, without what was said", logged.toString(StandardCharsets.UTF_8).contains("99") && !logged.toString(StandardCharsets.UTF_8).contains(" oi"), logged);
            restart(c);                                                         // Kiwi restarted between the invite and its use
            shown.clear();
            types(c, "99", "/entrar " + code.toLowerCase());
            check("the invite lets Bia in", channel(c).allowed("99"), Files.readString(FamilyPlugin.file));
            check("  … the assistant welcomes Bia, in Bia's own conversation", to("99").equals(List.of("LLM em " + p + "99")), shown);
            check("  … and tells whoever invited, in the conversation of the invite, even after a restart", to("42").equals(List.of("LLM em " + p + "42-ab12")), shown);
            check("  … each asked with the name, no fixed sentence shown", prompts.size() == 2 && prompts.stream().allMatch(e -> e.payload().contains("Bia"))
                    && List.of("99", "42").stream().allMatch(u -> to(u).stream().allMatch(s -> s.startsWith("LLM em "))), prompts);
            shown.clear();
            types(c, "99", "oi, Kiwi");
            check("from then on Kiwi answers", to("99").equals(List.of("LLM em " + p + "99")) && to("42").isEmpty(), shown);

            shown.clear(); prompts.clear();
            types(c, "55", "/entrar " + code);
            check("a used code: refused, and said so", !channel(c).allowed("55") && to("55").equals(List.of(text(c, "inviteInvalid", "55"))), shown);
            check("  … with no call to the assistant", prompts.isEmpty(), prompts);
            String late = invite(c, "Caio", p + "42");
            now = now.plus(Duration.ofHours(25));
            types(c, "66", "/join " + late);
            check("an expired code: refused, and said so", !channel(c).allowed("66") && to("66").equals(List.of(text(c, "inviteInvalid", "66"))), shown);
            String good = invite(c, "Duda", p + "42");
            for (int i = 0; i < 5; i++) types(c, "44", "/entrar ZZZZZZZ" + i);
            shown.clear();
            types(c, "44", "/entrar " + good);
            check("after 5 wrong tries, not even the right one, and it says to wait", !channel(c).allowed("44") && to("44").equals(List.of(text(c, "inviteLocked", "44"))), shown);
            shown.clear();
            types(c, "44", "deixa eu entrar"); types(c, "44", "por favor");
            check("anything else from someone not in never reaches the assistant", prompts.isEmpty() && to("44").size() == 1, shown);

            shown.clear();
            notices(c);
            check("a member gets no notice of the owner's", to("99").isEmpty() && to("42").size() == 2, shown);
            person(c, "remove", "{\"id\":\"bia\"}", p + "42");
            shown.clear();
            notices(c);
            check("removed from the house: no notice of the owner's either, with no restart", !channel(c).allowed("99") && to("99").isEmpty(), shown);
            check("  … and the owner still gets them", to("42").size() == 2, shown);
            channel(c).send("para todos", null);
            Thread.sleep(200);
            check("  … nor a message sent to every owner conversation", to("99").isEmpty() && to("42").contains("para todos"), shown);
            person(c, "add", "{\"name\":\"Bia\",\"channel\":\"" + c + ":99\",\"role\":\"admin\"}", p + "42");
            shown.clear();
            notices(c);
            check("back in the house as an admin: the notices come again", to("99").size() == 2 && to("42").size() == 2, shown);

            start(c, false);                                                    // no family: one owner, no invites
            types(c, "99", "/entrar ABCD2345");
            check("with no family, an invite gets the usual line, not silence", to("99").equals(List.of(text(c, "stranger", "99"))) && prompts.isEmpty(), shown);
            types(c, "42", "oi");
            check("  … and the owner talks as before", to("42").equals(List.of("LLM em " + p + "42")), shown);

            for (String key : List.of("stranger", "inviteInvalid", "inviteLocked"))
                check("the text '" + key + "' is in plugin.json, in both languages", !config(c).path("texts").path("pt").path(key).asText("").isBlank()
                        && !config(c).path("texts").path("en").path(key).asText("").isBlank(), config(c));
        }

        // Regression + feature tests: join includes admins in familia, English canonical roles & relations
        testJoinSpacesAndRelations();

        System.out.println("\n" + passed + " passed, " + failed + " failed");
        System.exit(failed == 0 ? 0 : 1);
    }

    static void testJoinSpacesAndRelations() throws Exception {
        Path tmp = Files.createTempDirectory("mk8-family-rel-");
        try {
            Path f = tmp.resolve("users.json");
            JsonNode famCfg = KernelEvent.MAPPER.readTree(Path.of("system/family/plugin.json").toFile()).path("config");
            FamilyPlugin.configure(famCfg);
            Household.read(f); // creates primary admin "dono"
            Household.update(f, KernelEvent.MAPPER.readTree("{\"id\":\"dono\",\"name\":\"Junior\",\"relation\":\"pai\"}"));

            // Invite with PT aliases (crianca -> child, filho -> son)
            Map<String, Object> inv = Household.invite(f,
                    KernelEvent.MAPPER.readTree("{\"name\":\"Enzo\",\"role\":\"crianca\",\"relation\":\"filho\"}"),
                    now, "tg-42");
            check("invite normalizes role crianca -> child", "child".equals(inv.get("role")), inv);
            check("invite normalizes relation filho -> son", "son".equals(inv.get("relation")), inv);

            // Join: must include admin "dono" in space "familia" so Enzo can see & reply to Junior immediately
            Map<String, Object> joined = Household.join(f, "telegram",
                    KernelEvent.MAPPER.readTree("{\"account\":\"99\",\"code\":\"" + inv.get("code") + "\"}"), now);
            check("join succeeded", joined != null && "enzo".equals(joined.get("joined")), joined);

            // Enzo sees Junior in person.list and both have canonical English roles & relations
            Map<String, Object> enzoList = Household.list(f, "enzo");
            @SuppressWarnings("unchecked")
            List<Map<String, Object>> people = (List<Map<String, Object>>) enzoList.get("people");
            check("invited member sees admin immediately (familia includes admins)",
                    people.stream().anyMatch(m -> "dono".equals(m.get("id")) && "dad".equals(m.get("relation"))), people);

            // Policy carries relation in principal stamp
            Map<String, Object> pol = Household.policy(Household.read(f));
            @SuppressWarnings("unchecked")
            List<Map<String, Object>> principals = (List<Map<String, Object>>) pol.get("principals");
            check("access.policy carries relation on principals",
                    principals.stream().anyMatch(m -> "dono".equals(m.get("id")) && "dad".equals(m.get("relation")))
                    && principals.stream().anyMatch(m -> "enzo".equals(m.get("id")) && "son".equals(m.get("relation"))), principals);

            // Enzo replies to "pai" (or "dad") via space.notify; signed with (son)
            Map<String, Object> n1 = Household.notice(f, "enzo", KernelEvent.MAPPER.readTree("{\"to\":\"pai\",\"text\":\"foi bom\"}"));
            check("member notifies admin by PT relation alias 'pai'", "dono".equals(n1.get("to")) && n1.get("text").toString().contains("Enzo (son)"), n1);

            // Second son added: notifying "son" must ask to disambiguate
            Household.add(f, KernelEvent.MAPPER.readTree("{\"name\":\"Lucas\",\"channel\":\"telegram:100\",\"role\":\"membro\",\"relation\":\"filho\"}"));
            boolean disambig = false;
            try { Household.notice(f, "dono", KernelEvent.MAPPER.readTree("{\"to\":\"son\",\"text\":\"oi\"}")); }
            catch (IllegalArgumentException e) { disambig = e.getMessage().contains("Enzo") && e.getMessage().contains("Lucas"); }
            check("two sons disambiguate by listing names", disambig, disambig);

            // Invalid relation (control char / too long) is refused
            boolean refusedRel = false;
            try { Household.relation("bad\nrel"); } catch (IllegalArgumentException e) { refusedRel = true; }
            check("invalid relation with control char is refused", refusedRel, refusedRel);
            boolean refusedLong = false;
            try { Household.relation("a".repeat(41)); } catch (IllegalArgumentException e) { refusedLong = true; }
            check("relation longer than 40 chars is refused", refusedLong, refusedLong);

            // Clearing relation via update("") removes it
            Map<String, Object> upd = Household.update(f, KernelEvent.MAPPER.readTree("{\"id\":\"lucas\",\"relation\":\"\"}"));
            check("clearing relation removes it", !upd.containsKey("relation"), upd);
        } finally {
            try (var s = Files.walk(tmp)) { for (Path p : s.sorted(Comparator.reverseOrder()).toList()) Files.deleteIfExists(p); }
        }
    }
}
