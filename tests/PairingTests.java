///usr/bin/env jbang "$0" "$@" ; exit $?
//JAVA 26+
//SOURCES ../system/telegram/TelegramPlugin.java
//SOURCES ../system/discord/DiscordPlugin.java
//SOURCES ../system/family/FamilyPlugin.java
//SOURCES ../../../kernel/Kernel.java
//SOURCES ../../../kernel/interceptors/access/AccessInterceptor.java

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import java.io.ByteArrayOutputStream;
import java.nio.file.*;
import java.util.*;

/**
 * PairingTests — a channel's pairing code links one more account of the OWNER: it says so whoever
 * asks for it, and where an access policy is in force (here the real family registry and the
 * kernel's own AccessInterceptor, reading the real manifests) only an admin gets one. Runs inside
 * an MK8 staging app (scripts/Test.java), with no kernel and no network.
 */
public class PairingTests {

    static int passed = 0, failed = 0;

    static void check(String name, boolean ok, Object got) {
        if (ok) { passed++; System.out.println("  PASS  " + name); }
        else { failed++; System.out.println("  FAIL  " + name + ": " + got); }
    }

    static JsonNode json(String s) throws Exception { return KernelEvent.MAPPER.readTree(s); }

    /** The app's folder: this test runs with it as the working directory. */
    static final Path APP = Path.of(System.getProperty("user.dir")).toAbsolutePath().normalize();

    static JsonNode capability(String plugin, String name) throws Exception {
        for (JsonNode c : json(Files.readString(APP.resolve("system/" + plugin + "/plugin.json"))).path("capabilities"))
            if (c.path("name").asText().equals(name)) return c;
        throw new IllegalStateException("no " + name);
    }

    static AccessInterceptor kernelRule(String... plugins) throws Exception {
        Set<String> guarded = new HashSet<>(), providers = new HashSet<>();
        for (String p : plugins) {
            JsonNode m = json(Files.readString(APP.resolve("system/" + p + "/plugin.json")));
            if (m.path("accessPolicy").asBoolean(false)) providers.add(m.path("id").asText());
            for (JsonNode c : m.path("capabilities")) if (c.path("guarded").asBoolean(false)) guarded.add(c.path("name").asText());
        }
        var a = new AccessInterceptor(null, null);
        a.configure(guarded, providers);
        return a;
    }

    @SuppressWarnings("unchecked")
    static Map<String, Object> setup(String channel, String action) throws Exception {
        return setup(channel, action, "owner");
    }

    static String code(String channel) { return channel.equals("telegram") ? TelegramPlugin.st.pairing.code : DiscordPlugin.st.pairing.code; }

    @SuppressWarnings("unchecked")
    static Map<String, Object> setup(String channel, String action, String forWhom) throws Exception {
        JsonNode in = json("{\"action\":\"" + action + "\",\"forWhom\":\"" + forWhom + "\"}");
        return (Map<String, Object>) (channel.equals("telegram") ? TelegramPlugin.capSetup(in) : DiscordPlugin.capSetup(in));
    }

    static void hear(String channel, JsonNode policy) {
        (channel.equals("telegram") ? TelegramPlugin.channel : DiscordPlugin.channel).policy(policy);
    }

    static void speak(boolean pt) { Channel.pt = pt; }

    public static void main(String[] args) throws Exception {
        Path dir = Files.createTempDirectory("pairing");
        TelegramPlugin.statePath = dir.resolve("telegram.json");
        TelegramPlugin.bot = new com.pengrad.telegrambot.TelegramBot("T");      // never called here
        TelegramPlugin.state = "connected";
        TelegramPlugin.botUsername = "KiwiTestBot";
        TelegramPlugin.globalOut = new ByteArrayOutputStream();
        TelegramPlugin.st.paired.add("42");
        TelegramPlugin.channel = TelegramPlugin.newChannel();
        DiscordPlugin.statePath = dir.resolve("discord.json");
        DiscordPlugin.token = "T"; DiscordPlugin.botId = "BOT"; DiscordPlugin.botName = "Kiwi"; DiscordPlugin.appId = "APP";
        DiscordPlugin.bus = new ByteArrayOutputStream();
        DiscordPlugin.st.paired.add("42");
        DiscordPlugin.channel = DiscordPlugin.newChannel();

        // The house: the owner (42 on both channels), Ana (a member) and Bia (a child).
        Path house = dir.resolve("users.json");
        for (String c : List.of("telegram:tg", "discord:dc"))
            Household.announce(house, json("{\"channel\":\"" + c.split(":")[0] + "\",\"prefix\":\"" + c.split(":")[1] + "\",\"accounts\":[\"42\"]}"));
        Household.add(house, json("{\"name\":\"Ana\",\"channel\":\"telegram:77\"}"));
        Household.add(house, json("{\"name\":\"Bia\",\"role\":\"crianca\",\"channel\":\"telegram:99\"}"));
        Household.update(house, json("{\"id\":\"ana\",\"addChannel\":\"discord:77\"}"));
        Household.update(house, json("{\"id\":\"bia\",\"addChannel\":\"discord:99\"}"));
        JsonNode policy = KernelEvent.MAPPER.valueToTree(Household.policy(Household.read(house)));

        for (String channel : List.of("telegram", "discord")) {
            String cap = "system." + channel + ".setup", prefix = channel.equals("telegram") ? "tg-" : "dc-";
            System.out.println("— " + channel);

            // Why it matters: an account that comes in by the code is the owner's.
            Path copy = dir.resolve(channel + "-house.json");
            Files.copy(house, copy);
            Household.announce(copy, json("{\"channel\":\"" + channel + "\",\"prefix\":\"" + prefix.replace("-", "") + "\",\"accounts\":[\"42\",\"555\"]}"));
            JsonNode owner = null;
            for (JsonNode p : KernelEvent.MAPPER.<JsonNode>valueToTree(Household.policy(Household.read(copy))).path("principals"))
                if (p.path("accounts").toString().contains(channel + ":555")) owner = p;
            check("with a family, an account linked by the code is the owner's, an admin", owner != null && owner.path("guarded").asBoolean() && owner.path("primary").asBoolean(), owner);

            var rule = kernelRule(channel, "family", "budget");
            rule.believe(KernelEvent.of("access.policy", KernelEvent.MAPPER.writeValueAsString(policy), "family"));
            check("a member cannot ask for a code", rule.denial(cap, prefix + "77") != null, "allowed");
            check("nor a child", rule.denial(cap, prefix + "99") != null, "allowed");
            check("nor a conversation nobody holds", rule.denial(cap, prefix + "31") != null, "allowed");
            check("the admin can", rule.denial(cap, prefix + "42") == null, rule.denial(cap, prefix + "42"));
            check("and a call from no conversation, as before", rule.denial(cap, null) == null, rule.denial(cap, null));
            check("a member still sends messages", rule.denial("system." + channel + ".send", prefix + "77") == null, "refused");
            check("with no family, the owner is not asked for anything", kernelRule(channel, "budget").denial(cap, prefix + "42") == null, "refused");

            Channel.texts = json(Files.readString(APP.resolve("system/" + channel + "/plugin.json"))).path("config").path("texts");
            for (boolean pt : new boolean[]{true, false}) {
                speak(pt);
                String lang = pt ? " (pt)" : " (en)", mine = pt ? "aparelho ou conta sua" : "device or account of yours", all = pt ? "como dono" : "as the owner";
                hear(channel, json("{}"));
                (channel.equals("telegram") ? TelegramPlugin.channel : DiscordPlugin.channel).principals = null;
                String alone = String.valueOf(setup(channel, "pair").get("nextStep"));
                check("the code says whose it is" + lang, alone.contains(mine) && alone.contains(all), alone);
                check("  … and that this Kiwi serves one person" + lang, alone.contains(pt ? "uma pessoa só" : "serves one person."), alone);
                check("  … keeping the code and how to use it" + lang, alone.contains("/pair " + setup(channel, "status").getOrDefault("pairingCode",
                        channel.equals("telegram") ? TelegramPlugin.st.pairing.code : DiscordPlugin.st.pairing.code)), alone);
                String before = code(channel);
                var refused = setup(channel, "pair", "someone_else");
                check("for someone else no code is made" + lang, !refused.containsKey("pairingCode") && !refused.containsKey("pairingLink") && !refused.toString().contains("/pair")
                        && before.equals(code(channel)) && refused.get("nextStep").toString().contains("has no invites"), refused);
                hear(channel, policy);
                String house2 = String.valueOf(setup(channel, "pair").get("nextStep"));
                check("with a family, it points to an invite" + lang, house2.contains(mine) && house2.contains(pt ? "peça um convite" : "ask for an invite")
                        && !house2.contains(pt ? "uma pessoa só" : "one person"), house2);
            }
            check("with a family, someone else is invited", setup(channel, "pair", "someone_else").get("nextStep").toString().contains("person.invite"), "no invite");
            for (String unsaid : List.of("", "my son")) {
                String why = "";
                try { setup(channel, "pair", unsaid); } catch (IllegalArgumentException e) { why = e.getMessage(); }
                check("not said for whom (\"" + unsaid + "\"): asked, and no code", why.contains("forWhom is required"), why);
            }
            var status = setup(channel, "status", "");
            check("checking the state gives no code", !status.containsKey("pairingCode") && !String.valueOf(status.get("nextStep")).contains("/pair"), status);
            String desc = capability(channel, cap).path("description").asText();
            check("the model reads it before choosing", desc.contains("never for another person") && desc.contains("forWhom"), desc);
        }
        System.out.println("\n" + passed + " passed, " + failed + " failed");
        System.exit(failed == 0 ? 0 : 1);
    }
}
