///usr/bin/env jbang "$0" "$@" ; exit $?
//JAVA 26+
//SOURCES ../system/console/ConsolePlugin.java
//SOURCES ../system/telegram/TelegramPlugin.java
//SOURCES ../system/discord/DiscordPlugin.java

import com.fasterxml.jackson.databind.JsonNode;
import java.io.*;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.util.*;

/**
 * ChannelNotesTests — who says what in a channel: what happened goes to the assistant as a note, a
 * secret counts as saved only once the vault confirms it, and what must be said without the
 * assistant comes from plugin.json, the same in the three channels. Runs inside an MK8 staging app
 * (scripts/Test.java), with no kernel and no network.
 */
public class ChannelNotesTests {

    static int passed = 0, failed = 0;

    static void check(String name, boolean ok, Object got) {
        if (ok) { passed++; System.out.println("  PASS  " + name); }
        else { failed++; System.out.println("  FAIL  " + name + ": " + got); }
    }

    static final ByteArrayOutputStream bus = new ByteArrayOutputStream();
    static final List<String> shown = Collections.synchronizedList(new ArrayList<>());

    static Channel channel() {
        bus.reset(); shown.clear();
        Channel ch = new Channel("telegram", "tg", "7", new Channel.Surface() {
            @Override public void text(String c, String t) { shown.add(t); }
            @Override public void redact(String c, Object ref) { shown.add("redact:" + ref); }
        }, () -> bus);
        ch.session("7");
        return ch;
    }

    static List<JsonNode> sent() {
        List<JsonNode> out = new ArrayList<>();
        byte[] all; synchronized (bus) { all = bus.toByteArray(); }
        var in = java.nio.ByteBuffer.wrap(all);                               // each event: its length, then its JSON
        while (in.remaining() > 4) {
            byte[] one = new byte[in.getInt()];
            in.get(one);
            out.add(Channel.tree(new String(one, StandardCharsets.UTF_8)));
        }
        return out;
    }

    static List<String> prompts() {
        return sent().stream().filter(e -> e.path("type").asText().equals("chat.prompt"))
                .map(e -> Channel.tree(e.path("payload").asText()).path("text").asText()).toList();
    }

    static List<JsonNode> sets() { return sent().stream().filter(e -> e.path("type").asText().equals("capability.invoke")).toList(); }

    static void ask(Channel ch, String key) {
        ch.handle(KernelEvent.withSession("secret.elicit", "{\"sessionId\":\"tg-7\",\"key\":\"" + key + "\",\"prompt\":\"" + key + "?\"}", "vault", "tg-7"));
    }

    /** What the vault answers to the n-th secret.set. */
    static boolean vault(Channel ch, int n, boolean ok) {
        JsonNode set = sets().get(n);
        String corr = set.path("correlationId").asText(null);
        return ch.handle(KernelEvent.withCorrelation(ok ? "capability.result" : "capability.error",
                ok ? "{\"result\":\"stored\"}" : "{\"error\":\"vault unavailable: VALUE-1 refused\"}", "vault", corr, "tg-7"));
    }

    static void secrets() throws Exception {
        Channel ch = channel();
        ask(ch, "K1");
        ch.inbound("7", "7", "VALUE-1", 55);
        check("nobody is told it was saved before the vault answers", prompts().isEmpty() && shown.stream().noneMatch(s -> s.startsWith("✅")), prompts() + " " + shown);
        check("the message with the secret is erased at once", shown.contains("redact:55"), shown);
        vault(ch, 0, true);
        check("confirmed: the assistant goes on", prompts().equals(List.of(Channel.SECRET_NUDGE)), prompts());
        vault(ch, 0, true);
        check("a repeated answer is not told twice", prompts().size() == 1, prompts());

        ch = channel();
        ask(ch, "K1");
        ch.inbound("7", "7", "VALUE-1", 55);
        vault(ch, 0, false);
        check("refused: the assistant knows which one failed", prompts().size() == 1 && prompts().getFirst().contains("K1")
                && !prompts().getFirst().equals(Channel.SECRET_NUDGE), prompts());
        check("no value in what the assistant gets", prompts().stream().noneMatch(p -> p.contains("VALUE-1")), prompts());

        ch = channel();
        ask(ch, "K1");
        ch.inbound("7", "7", "  ", null);
        check("an empty message is no secret: still waiting for it", sent().isEmpty() && ch.hasPendingSecret("7"), sent());

        ch = channel();
        ask(ch, "K1"); ask(ch, "K2");
        ch.inbound("7", "7", "VALUE-1", 1);
        vault(ch, 0, false);
        check("one still to give: nothing said yet", prompts().isEmpty(), prompts());
        ch.inbound("7", "7", "VALUE-2", 2);
        vault(ch, 1, true);
        check("two secrets, one note: one failed, one saved", prompts().size() == 1 && prompts().getFirst().contains("K1") && prompts().getFirst().contains("K2"), prompts());

        ch = channel();
        ask(ch, "K1");
        ch.inbound("7", "7", "/cancel", null);
        check("cancelled: the assistant, who was waiting, is told", sets().isEmpty() && prompts().size() == 1 && prompts().getFirst().contains("K1"), sent());
        ch.inbound("7", "7", "oi", null);
        check("after it, an ordinary message is one", prompts().size() == 2 && prompts().getLast().equals("oi"), prompts());

        ch = channel();
        try { Channel.class.getDeclaredField("vaultWaitMs").setLong(null, 50); } catch (ReflectiveOperationException none) { /* the channel does not wait */ }
        ask(ch, "K1");
        ch.inbound("7", "7", "VALUE-1", 1);
        for (int i = 0; i < 100 && prompts().isEmpty(); i++) Thread.sleep(20);
        check("the vault never answers: told as not saved", prompts().size() == 1 && prompts().getFirst().contains("K1") && !prompts().getFirst().equals(Channel.SECRET_NUDGE), prompts());
    }

    static void problems() {
        Channel.Download fails = () -> { throw new IllegalStateException("HTTP 404 at https://api.telegram.org/file/bot123:TOKEN/photo.jpg"); };
        Map<String, java.util.function.Consumer<Channel>> cases = new LinkedHashMap<>();
        cases.put("photo, no reader", ch -> ch.photo("7", "7", "what is it?", () -> null));
        cases.put("photo, not received", ch -> { ch.describeWith((f, q) -> "x"); ch.photo("7", "7", "what is it?", fails); });
        cases.put("photo, nothing seen", ch -> { ch.describeWith((f, q) -> ""); ch.photo("7", "7", "what is it?", () -> null); });
        cases.put("voice, no reader", ch -> ch.voice("7", "7", "", 3, () -> null));
        cases.put("voice, too long", ch -> { ch.transcribeWith((f, l) -> "x"); ch.voice("7", "7", "", 7200, () -> null); });
        cases.put("voice, nothing heard", ch -> { ch.transcribeWith((f, l) -> ""); ch.voice("7", "7", "", 3, () -> null); });
        cases.put("voice, not received", ch -> { ch.transcribeWith((f, l) -> "x"); ch.voice("7", "7", "", 3, fails); });
        cases.put("file, not received", ch -> ch.document("7", "7", "what is it?", "application/pdf", null, fails));
        cases.put("file, not saved", ch -> ch.document("7", "7", "what is it?", "application/pdf", null, () -> null));
        cases.forEach((name, run) -> {
            Channel ch = channel();
            var log = new ByteArrayOutputStream();
            PrintStream err = System.err;
            System.setErr(new PrintStream(log, true, StandardCharsets.UTF_8));
            try { run.accept(ch); } finally { System.setErr(err); }
            check(name + ": nor in the log", !log.toString(StandardCharsets.UTF_8).contains("TOKEN"), log);
            check(name + ": the assistant is told, no fixed line", prompts().size() == 1 && shown.isEmpty(), prompts() + " " + shown);
            check(name + ": no address (it may carry a token)", prompts().stream().noneMatch(p -> p.contains("TOKEN") || p.contains("http")), prompts());
            if (!name.startsWith("voice")) check(name + ": her caption goes with it", prompts().stream().anyMatch(p -> p.contains("what is it?")), prompts());
        });
        Channel ch = channel();
        ch.photo("8", "8", "", fails); ch.voice("8", "8", "", 3, fails); ch.document("8", "8", "", "", null, fails);
        check("a stranger never reaches the assistant", sent().isEmpty() && shown.size() == 3, sent() + " " + shown);
    }

    static JsonNode texts(String plugin) throws Exception {
        return KernelEvent.MAPPER.readTree(Files.readString(Path.of("system", plugin, "plugin.json"))).path("config").path("texts");
    }

    static Set<String> keys(JsonNode n) { Set<String> k = new TreeSet<>(); n.fieldNames().forEachRemaining(k::add); return k; }

    /** The texts of the shared part: the ones the three channels have. */
    static Set<String> shared() throws Exception {
        Set<String> k = keys(texts("console").path("en"));
        for (String p : List.of("telegram", "discord")) k.retainAll(keys(texts(p).path("en")));
        return k;
    }

    static void texts() throws Exception {
        JsonNode console = texts("console");
        Set<String> shared = shared();
        check("the three channels have the shared texts", shared.size() >= 10, shared);
        for (String p : List.of("console", "telegram", "discord")) {
            JsonNode t = texts(p);
            for (String lang : keys(t)) {
                check(p + ": every text in " + lang, keys(t.path(lang)).equals(keys(t.path("en"))), keys(t.path(lang)));
                for (String k : shared) check(p + " " + lang + "/" + k + ": as in the console", t.path(lang).path(k).equals(console.path(lang).path(k)), t.path(lang).path(k));
                for (String k : keys(t.path("en"))) check(p + " " + lang + "/" + k + ": the same {…} and commands", marks(t.path(lang).path(k).asText()).equals(marks(t.path("en").path(k).asText())), t.path(lang).path(k));
            }
        }
        for (String f : List.of("Channel", "SlashCommands")) {
            String code = Files.readString(Path.of("helpers", f + ".java"));
            Set<String> used = new TreeSet<>();
            var m = java.util.regex.Pattern.compile("\\btext\\(\"(\\w+)\"").matcher(code);
            while (m.find()) used.add(m.group(1));
            used.remove("stranger");                                           // a channel people write to has its own
            check(f + ": every text it uses is in plugin.json", shared.containsAll(used) && !used.isEmpty(), used);
            check(f + ": no line of its own in the code", !java.util.regex.Pattern.compile("\\bsay\\(\\s*\"|\\bpt \\? \"(?!pt\"|Portuguese\")").matcher(code).find(), f);
        }
    }

    /** What each channel says is in its plugin.json, and nothing there is left over. */
    static void channels() throws Exception {
        Set<String> shared = shared();
        for (var of : Map.of("telegram", List.of("TelegramPlugin"), "discord", List.of("DiscordPlugin", "DiscordText"),
                "console", List.of("ConsolePlugin", "ConsoleTheme", "MarkdownAnsi")).entrySet()) {
            Set<String> mine = keys(texts(of.getKey()).path("en")), used = new TreeSet<>(Set.of("inviteInvalid", "inviteLocked"));   // the reasons of channel.refused
            if (of.getKey().equals("console")) used.clear();
            for (String f : of.getValue()) {
                String code = Files.readString(Path.of("system", of.getKey(), f + ".java")).replaceAll("(?m)//.*$|^\\s*/?\\*.*$", "");
                var m = java.util.regex.Pattern.compile("\"(\\w+)\"").matcher(code);
                while (m.find()) if (mine.contains(m.group(1))) used.add(m.group(1));
                var t = java.util.regex.Pattern.compile("\\btext(?:In\\(\"\\w\\w\", |\\()\"(\\w+)\"").matcher(code);
                while (t.find()) check(f + ": the text " + t.group(1) + " is in plugin.json", mine.contains(t.group(1)), mine);
                check(f + ": no line of its own in the code", !java.util.regex.Pattern.compile("\\bsay\\(\\s*\"|\\bpt\\s*\\?\\s*\"|equals\\([\\w.]*language\\)\\s*\\?|PHRASES").matcher(code).find(), f);
                var quoted = java.util.regex.Pattern.compile("\"[^\"\\n]*[ãõçáéíóúâêô][^\"\\n]*\"").matcher(code);
                check(f + ": no Portuguese in the code", !quoted.find(), quoted.reset().results().map(r -> r.group()).toList());
            }
            Set<String> left = new TreeSet<>(mine);
            left.removeAll(shared); left.removeAll(used);
            check(of.getKey() + ": no text left over in plugin.json", left.isEmpty(), left);
        }
        check("working, with no status: a symbol", TelegramPlugin.toThinkingHtml("").equals("⏳") && !DiscordText.statusLine(null, 0, 0).matches("(?s).*\\p{L}{2,}.*"), DiscordText.statusLine(null, 0, 0));
        DiscordPlugin.configure(KernelEvent.MAPPER.readTree(Files.readString(Path.of("system/discord/plugin.json"))).path("config"));
        check("Discord's presence: symbols", DiscordPlugin.idleStatus.equals("✨") && DiscordPlugin.busyStatus.equals("🧠"), DiscordPlugin.idleStatus + DiscordPlugin.busyStatus);
    }

    /** What the console prints for a line typed in it. */
    static String typed(ConsolePlugin console, String line) {
        PrintStream out = System.out;
        var screen = new ByteArrayOutputStream();
        System.setOut(new PrintStream(screen, true, StandardCharsets.UTF_8));
        try { console.handleInput(line); } finally { System.setOut(out); }
        return ConsoleTheme.stripAnsi(screen.toString(StandardCharsets.UTF_8)).strip();
    }

    /** The console's screens: labels from plugin.json in the owner's language, symbols for the rest, no sentence in the code. */
    static void console() throws Exception {
        String code = Files.readString(Path.of("system/console/ConsolePlugin.java")).replaceAll("(?m)//.*$|^\\s*/?\\*.*$|^.*System\\.err.*$", "");
        var sentence = java.util.regex.Pattern.compile("\"[^\"\\n]*\\b[A-Za-z]{2,} [a-z]{2,}\\b[^\"\\n]*\"").matcher(code.replaceAll("/\\w+ \\w+", "/"));   // a command and its argument are no sentence
        check("console: no sentence in the code", !sentence.find(), sentence.reset().results().map(r -> r.group()).toList());

        var label = java.util.regex.Pattern.compile("\"[^\"\\n]*\\b(?!workflows)[a-z]{3,}: ?\"").matcher(code.replaceAll("/\\w+ \\w+", "/"));
        check("console: no label in the code", !label.find(), label.reset().results().map(r -> r.group()).toList());

        JsonNode config = KernelEvent.MAPPER.readTree(Files.readString(Path.of("system/console/plugin.json"))).path("config");
        JsonNode before = Channel.texts;
        boolean pt = Channel.pt;
        try {
            for (boolean portuguese : new boolean[]{false, true}) {
                Channel.pt = portuguese;
                String in = portuguese ? "console in Portuguese, " : "console in English, ";
                ConsolePlugin c = new ConsolePlugin();
                c.configure(config);
                String lang = portuguese ? "pt" : "en";
                String help = typed(c, "/help");
                Set<String> listed = new TreeSet<>();
                for (String list : List.of("screenCommands", "commands")) for (JsonNode one : config.path(list)) {
                    listed.add(one.path("name").asText());
                    check(in + "help: " + one.path("name").asText(), help.contains(one.path("usage").path(lang).asText("?")), help);
                }
                var cases = java.util.regex.Pattern.compile("case ((?:\"/\\w+\"(?:, )?)+) ->").matcher(code);
                Set<String> missing = new TreeSet<>();
                while (cases.find()) { String first = cases.group(1).split("\"")[1]; if (!listed.contains(first)) missing.add(first); }
                check(in + "help: no command left out", missing.isEmpty(), missing);
                check(in + "ghost text and help know the same commands", listed.stream().allMatch(n -> c.suggestLine(n.substring(0, n.length() - 1)) != null), listed);
                c.catalogCaps.put("tool.x", new ConsolePlugin.CapInfo("tool.x", "x", "tool", "d"));
                c.agentStatus.put("writer", "BUSY");
                String status = typed(c, "/status");
                check(in + "status: every value, no mark left", status.contains("console-local") && status.contains("1") && !status.matches("(?s).*\\{\\w+\\}.*"), status);
                check(in + "status: in its language", status.contains(portuguese ? "Sessão" : "Session"), status);
                check(in + "agents", typed(c, "/agents").contains("@writer"), typed(c, "/agents"));
                check(in + "tools", typed(c, "/tools").contains("tool.x"), typed(c, "/tools"));
                String tables = typed(c, "/agents") + typed(c, "/tools");
                check(in + "the tables' titles in its language", tables.contains(portuguese ? "Capacidades" : "Capabilities") && tables.contains(portuguese ? "Provedor" : "Provider")
                        && (!portuguese || !tables.contains("Capabilit")), tables);
                for (String wrong : List.of("/mode x", "/theme x", "/invoke")) {
                    String said = typed(c, wrong);
                    check(in + wrong + ": how to use it", said.contains(wrong.split(" ")[0] + " <") && said.contains(portuguese ? "Uso" : "Usage"), said);
                }
                check(in + "/invoke with a broken JSON", typed(c, "/invoke tool.x {a").startsWith("✗"), typed(c, "/invoke tool.x {a"));
                check(in + "several lines: how to end", typed(c, "\"\"\"").contains("/send") && c.multilineMode.get(), c.multilineMode);
                check(in + "several lines: given up", typed(c, "/cancel").contains("✗") && !c.multilineMode.get(), c.multilineMode);
            }
            ConsolePlugin c = new ConsolePlugin();
            c.configure(config);
            c.bus = new ByteArrayOutputStream();
            ConsolePlugin.askWaitMs = 50;
            PrintStream out = System.out;
            var screen = new ByteArrayOutputStream();
            System.setOut(new PrintStream(screen, true, StandardCharsets.UTF_8));
            try {
                c.handleInput("/invoke tool.silent");
                for (int i = 0; i < 100 && !screen.toString(StandardCharsets.UTF_8).contains("⌛"); i++) Thread.sleep(20);
            } finally { System.setOut(out); }
            check("console: a capability that never answers is said so", screen.toString(StandardCharsets.UTF_8).contains("⌛"), screen);
        } finally { Channel.texts = before; Channel.pt = pt; }
    }

    /** A file goes with the next answer, whatever its words. */
    static void files() throws Exception {
        for (String words : List.of("Continuo em segundo plano.", "I keep working in the background.")) {
            List<String> sent = new ArrayList<>();
            Channel ch = new Channel("telegram", "tg", "7", new Channel.Surface() {
                @Override public void text(String c, String t) {}
                @Override public void file(String c, Path f) { sent.add(f.getFileName().toString()); }
            }, () -> bus);
            ch.session("7");
            Path f = Files.writeString(Files.createTempDirectory("mk8ch").resolve("relatorio.csv"), "x");
            ch.handle(KernelEvent.withSession("workspace.file.updated", "{\"path\":" + KernelEvent.MAPPER.writeValueAsString(f.toString()) + "}", "tool-filesystem", "tg-7"));
            check("a file waits for the answer", sent.isEmpty(), sent);
            ch.handle(KernelEvent.withSession("chat.response", KernelEvent.MAPPER.writeValueAsString(Map.of("response", words)), "assistant", "tg-7"));
            check("and goes with it: " + words, sent.equals(List.of("relatorio.csv")), sent);
        }
    }

    /** What a translation must keep: {names} and the commands that are the same in both languages. */
    static Set<String> marks(String s) {
        Set<String> k = new TreeSet<>();
        var m = java.util.regex.Pattern.compile("\\{\\w+\\}|/(?:reset|cancel|help|pair)\\b").matcher(s);
        while (m.find()) k.add(m.group());
        return k;
    }

    static void fallback() throws Exception {
        JsonNode before = Channel.texts;
        try {
            Channel.texts = KernelEvent.MAPPER.readTree("{\"en\":{\"secretNote\":\"only in English\"},\"pt\":{}}");
            Channel.pt = true;
            Channel ch = channel();
            ask(ch, "K1");
            check("a text missing in a language is said in English, never silence", shown.size() == 1 && shown.getFirst().contains("only in English"), shown);
            Channel.texts = KernelEvent.MAPPER.readTree("{\"en\":{\"stranger\":\"x\"},\"pt\":{\"stranger\":\"\"}}");
            ch = channel();
            ch.inbound("8", "8", "oi", null);
            Channel.texts = KernelEvent.MAPPER.readTree("{\"en\":{\"spokenRest\":\"\"},\"pt\":{\"spokenRest\":\"\"}}");
            check("with that line emptied, a cut answer still comes in writing", Channel.needsWrittenCopy("x", Channel.speakable("Uma frase comprida. ".repeat(100))) && !Channel.needsWrittenCopy("x", Channel.speakable("Curta.")), "");
            check("working, with no status: no empty markup", TelegramPlugin.toThinkingHtml("⏳").equals("⏳"), TelegramPlugin.toThinkingHtml("⏳"));
            check("a text the owner emptied says nothing", shown.isEmpty() && sent().isEmpty(), shown);
        } finally { Channel.texts = before; }
    }

    public static void main(String[] args) throws Exception {
        Channel.texts = texts("telegram");
        secrets();
        problems();
        texts();
        fallback();
        channels();
        console();
        files();
        System.out.println("\n" + passed + " passed, " + failed + " failed");
        System.exit(failed == 0 ? 0 : 1);
    }
}
