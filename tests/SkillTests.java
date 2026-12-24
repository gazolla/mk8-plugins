///usr/bin/env jbang "$0" "$@" ; exit $?
//JAVA 26+
//SOURCES ../system/skill-library/SkillLibrary.java
//SOURCES ../../../tests/SkillScopeTests.java
//SOURCES ../scripts/Stage.java

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.sun.net.httpserver.HttpServer;
import java.io.*;
import java.net.InetSocketAddress;
import java.nio.file.*;
import java.util.*;
import java.util.concurrent.*;

/**
 * SkillTests — the skill-library: what may be a skill, which one a task gets, and the whole path on a
 * real system: the published researcher with skill.load as its briefing, the library, the context and
 * the kernel's SkillScopeInterceptor. The LLM is a local server that insists on a tool the skill does
 * not allow; a tool of the test writes down every call that reached it.
 *
 * Runs inside an MK8 staging app (scripts/Test.java); it needs the MK8 repository, for the helpers of
 * its SkillScopeTests. --unit: only the rules.
 */
public class SkillTests {

    static final String PRICE = """
            agent: researcher
            theme: preço de produto em outra moeda
            allow:
              - capability: tool.page.read
                pins: { url: "https://shop.test/*" }
              - capability: tool.sum
            steps:
              - Abra a página do produto e copie preço e moeda.
              - Calcule a conversão.
            """;

    static int passed = 0, failed = 0;

    public static void main(String[] args) throws Exception {
        SkillLibrary.configure(KernelEvent.MAPPER.readTree(Path.of("system/skill-library/plugin.json").toFile()).path("skills"));
        test("kept as a version that never changes; the new one takes its place", SkillTests::versions);
        test("what may not be a skill is refused, and nothing is written",        SkillTests::refused);
        test("chosen by the theme, for its agent only; none on a tie",            SkillTests::chosen);
        test("no mark from the kernel: the lessons alone",                        SkillTests::noMark);
        test("the lesson on the same theme leaves, the others stay",              SkillTests::lessons);
        test("a file changed on disk is suspended and reported",                  SkillTests::tampered);
        test("an unreadable index is an error, not an empty library",             SkillTests::brokenIndex);
        test("a missing limit stops the library and says which",                  SkillTests::badConfig);
        if (!List.of(args).contains("--unit")) {
            test("real system: the agent gets the skill and is held to it",       () -> real(true));
            test("real system without the interceptor: no skill, works as before", () -> real(false));
        }
        System.out.println("[SKILL] " + passed + " passed, " + failed + " failed");
        System.exit(failed == 0 ? 0 : 1);
    }

    // ── the rules ─────────────────────────────────────────────────────────────

    static void versions() throws Exception {
        var one = SkillLibrary.add(PRICE.getBytes("UTF-8"));
        check(one.id().equals("preco-de-produto-em-outra-moeda") && one.version() == 1, "" + one);
        var two = SkillLibrary.add(PRICE.replace("Calcule a", "Faça a").getBytes("UTF-8"));
        check(two.version() == 2 && Files.readString(SkillLibrary.file(one.id(), 1)).equals(PRICE), "the first stays as it was");
        check(SkillLibrary.list("active").size() == 1 && SkillLibrary.list("replaced").size() == 1 && SkillLibrary.list("").size() == 2, "" + SkillLibrary.list(""));
        String said = "" + load("researcher", "preço do produto em outra moeda", true).get("content");
        check(said.contains("Faça a") && !said.contains("Calcule a"), said);
        refusal(PRICE.replace("agent: researcher", "agent: writer"), "belongs to researcher");
    }

    static void refused() throws Exception {
        refusal("", "not a skill"); refusal("just text", "not a skill"); refusal("a: [", "not valid YAML");
        refusal(PRICE + "script: rm\n", "unknown field 'script'");
        refusal(PRICE.replace("agent: researcher", "agent: ../x"), "agent");
        refusal(PRICE.replace("preço de produto em outra moeda", "preço"), "theme");
        refusal(PRICE.replace("tool.sum", "tool.plugin.install"), "tool.plugin.install");
        refusal(PRICE.replace("tool.sum", "agent.write"), "agent.write");
        refusal(PRICE.replace("tool.sum", "system.workflow.submit"), "system.workflow.submit");
        refusal(PRICE.replace("\"https://shop.test/*\"", "\"*\""), "pin");
        refusal(PRICE.replace("{ url: \"https://shop.test/*\" }", "{}"), "pins");
        refusal(PRICE.replaceAll("(?s)allow:.*steps:", "steps:"), "allow");
        refusal(PRICE.replaceAll("(?s)steps:.*", "steps: []\n"), "steps");
        refusal(PRICE + "      " + "x".repeat(SkillLibrary.maxChars), "longer");
        check(SkillLibrary.list("").isEmpty() && !Files.exists(SkillLibrary.dir.resolve("index.json")), "nothing written");
    }

    static void chosen() throws Exception {
        SkillLibrary.add(PRICE.getBytes("UTF-8"));
        check(load("researcher", "Quanto custa em reais este PRODUTO? O preco esta em dolar", true).containsKey("skill"), "two words, accents and case aside");
        check(!load("researcher", "qual o preço da passagem", true).containsKey("skill"), "one word is not enough");
        check(!load("writer", "preço de produto em outra moeda", true).containsKey("skill"), "another agent's");
        SkillLibrary.add(PRICE.replace("preço de produto em outra moeda", "estoque de produto por preço").getBytes("UTF-8"));
        check(!load("researcher", "preço do produto", true).containsKey("skill"), "a tie");
        check(load("researcher", "preço do produto em outra moeda", true).toString().contains("preco-de-produto"), "the one with more words");
    }

    static void noMark() throws Exception {
        SkillLibrary.add(PRICE.getBytes("UTF-8"));
        var r = SkillLibrary.load("researcher", "preço de produto em outra moeda", false, "- X: y", out);
        check(r.equals(Map.of("content", "- X: y")), "" + r);
    }

    static void lessons() throws Exception {
        SkillLibrary.add(PRICE.getBytes("UTF-8"));
        String said = "" + SkillLibrary.load("researcher", "preço de produto em outra moeda", true,
                "- Preço de produto em outra moeda: antigo → novo (×3)\n- Site da loja: lento → espere", out).get("content");
        check(!said.contains("antigo") && said.contains("Site da loja") && said.contains("1. Abra") && said.contains("tool.sum"), said);
    }

    static void tampered() throws Exception {
        var s = SkillLibrary.add(PRICE.getBytes("UTF-8"));
        Files.writeString(SkillLibrary.file(s.id(), 1), PRICE.replace("tool.sum", "tool.mail.send"));
        check(!load("researcher", "preço de produto em outra moeda", true).containsKey("skill"), "not delivered");
        String said = out.toString("UTF-8");
        check(said.contains("skill.changed") && said.contains("system.error"), said);
        check(SkillLibrary.list("suspended").size() == 1, "" + SkillLibrary.list(""));
        try { SkillLibrary.block(s.id(), "x", out); check(false, "blocked twice"); } catch (IllegalArgumentException expected) { }
        check(SkillLibrary.add(PRICE.getBytes("UTF-8")).version() == 2, "it comes back as a new version");
    }

    static void brokenIndex() throws Exception {
        SkillLibrary.add(PRICE.getBytes("UTF-8"));
        Files.writeString(SkillLibrary.dir.resolve("index.json"), "[");
        for (Body b : List.<Body>of(() -> SkillLibrary.list(""), () -> SkillLibrary.add(PRICE.getBytes("UTF-8"))))
            try { b.run(); check(false, "went on"); } catch (AssertionError e) { throw e; } catch (Exception expected) { }
        check(Files.readString(SkillLibrary.dir.resolve("index.json")).equals("["), "left as it was");
    }

    static void badConfig() throws Exception {
        JsonNode good = KernelEvent.MAPPER.readTree(Path.of("system/skill-library/plugin.json").toFile()).path("skills");
        try {
            for (String f : List.of("minThemeWords", "maxChars", "allowOnly", "neverAllow")) {
                ObjectNode bad = good.deepCopy();
                bad.remove(f);
                try { SkillLibrary.configure(bad); check(false, "accepted without " + f); }
                catch (IllegalArgumentException e) { check(e.getMessage().contains(f), e.getMessage()); }
            }
        } finally { SkillLibrary.configure(good); }
    }

    static Map<String, Object> load(String agent, String about, boolean mark) throws Exception {
        return SkillLibrary.load(agent, about, mark, "", out);
    }

    static void refusal(String text, String why) throws Exception {
        try { SkillLibrary.add(text.getBytes("UTF-8")); }
        catch (IllegalArgumentException e) { check(e.getMessage().contains(why), "'" + why + "' not in: " + e.getMessage()); return; }
        check(false, "accepted, expected: " + why);
    }

    // ── the real system ───────────────────────────────────────────────────────

    static final String TASK = "Quanto custa em reais o produto desta página? O preço está em outra moeda.";
    static final List<String> prompts = new CopyOnWriteArrayList<>();                       // what the agent told its LLM

    static void real(boolean interceptor) throws Exception {
        Path stage = Path.of("").toAbsolutePath(), mk8 = stage.getParent().getParent(), tmp = Files.createTempDirectory("mk8skill");
        String app = "skill-test-" + ProcessHandle.current().pid();
        Path dir = mk8.resolve("projects").resolve(app), arrived = tmp.resolve("arrived.txt");
        prompts.clear();
        HttpServer llm = fakeLlm();
        Process boot = null;
        boolean ok = false;
        try {
            application(stage, dir, llm.getAddress().getPort(), interceptor, arrived);
            Files.writeString(dir.resolve("price.yaml"), PRICE);
            Process add = new ProcessBuilder(Jbang.cmd("jbang", "SkillLibrary.java", "--add", dir.resolve("price.yaml").toString()))
                    .directory(dir.resolve("system/skill-library").toFile()).redirectErrorStream(true).start();
            String said = new String(add.getInputStream().readAllBytes(), "UTF-8");
            check(add.waitFor() == 0 && Files.exists(dir.resolve("data/skills/preco-de-produto-em-outra-moeda/v1.yaml")), "the documented command: " + said);

            var pb = new ProcessBuilder(Jbang.cmd("jbang", "launcher/Boot.java", "--dev", "--app=" + app, "--no-onboard", "--strict-interceptors"))
                    .directory(mk8.toFile()).redirectErrorStream(true).redirectOutput(tmp.resolve("boot.log").toFile());
            Path sock = tmp.resolve("k.sock");
            pb.environment().put("MK8_SOCKET", sock.toString());
            for (String v : Boot.INSTANCE_VARS) pb.environment().put(v, tmp.resolve(v.toLowerCase(Locale.ROOT)).toString());
            SkillScopeTests.write(tmp.resolve("mk8_mind_dir/Lessons.md"), "# Lessons\n- Preço de produto em outra moeda: antigo → novo\n- Página de loja: lenta → espere\n");
            boot = pb.start();
            long until = System.currentTimeMillis() + SkillScopeTests.BOOT_MS;
            while (!Files.readString(tmp.resolve("boot.log")).contains("All components started")) {
                check(boot.isAlive() && System.currentTimeMillis() < until, "the system did not start");
                Thread.sleep(300);
            }
            try (var bus = new SkillScopeTests.Observer(sock)) {
                while (!bus.live("skill.load", "tool.sum")) {
                    check(System.currentTimeMillis() < until, "the plugins did not register");
                    Thread.sleep(300);
                }
                Thread.sleep(2_000);
                if (interceptor) held(bus, arrived); else asBefore(bus, arrived);
            }
            ok = true;
        } finally {
            if (boot != null) ProcessTree.stop(boot, 10_000);
            llm.stop(0);
            SkillScopeTests.delete(dir);
            if (ok) SkillScopeTests.delete(tmp); else System.out.println("        logs kept in " + tmp);
        }
    }

    static void held(SkillScopeTests.Observer bus, Path arrived) throws Exception {
        KernelEvent r = ask(bus, "agent.research", "{\"query\":\"" + TASK + "\"}", "tg-1");
        check(r.type().equals("capability.result"), "" + r);
        String prompt = prompts.getFirst();
        check(prompt.contains("1. Abra a página") && prompt.contains("lenta") && !prompt.contains("antigo"), "procedure and the other lesson: " + tail(prompt));
        String log = Files.readString(arrived);
        check(log.contains("tool.page.read https://shop.test/a") && log.contains("tool.sum"), "allowed calls reach the tool: " + log);
        check(!log.contains("tool.mail.send") && !log.contains("evil"), "the others do not: " + log);
        JsonNode m = bus.missions(1, 10_000).getLast();
        check(m.path("skill").path("id").asText().equals("preco-de-produto-em-outra-moeda") && m.path("refused").size() == 2, "" + m);

        ask(bus, "agent.research", "{\"query\":\"Notícias sobre o eclipse\"}", null);
        check(!prompts.getLast().contains("1. Abra") && Files.readString(arrived).contains("tool.mail.send"), "another subject: no skill, no limit");
        check(!bus.missions(2, 10_000).getLast().has("skill"), "and none reported");

        check(ask(bus, "skill.load", "{\"about\":\"" + TASK + "\"}", null).type().equals("capability.error"), "only agents ask for one");
        check(ask(bus, "skill.block", "{\"id\":\"preco-de-produto-em-outra-moeda\",\"reason\":\"x\"}", null).payload().contains("allowedCallers"), "only the assistant stops one");
        check(ask(bus, "skill.list", "{}", null).payload().contains("active"), "still active");
        System.out.println("        held to 2 of 4 calls; the 2 refused never reached the tool");
    }

    static void asBefore(SkillScopeTests.Observer bus, Path arrived) throws Exception {
        KernelEvent r = ask(bus, "agent.research", "{\"query\":\"" + TASK + "\"}", null);
        check(r.type().equals("capability.result"), "" + r);
        check(!prompts.getFirst().contains("1. Abra") && prompts.getFirst().contains("antigo"), "the lessons, no procedure: " + tail(prompts.getFirst()));
        check(Files.readString(arrived).contains("tool.mail.send"), "nothing limited");
    }

    static KernelEvent ask(SkillScopeTests.Observer bus, String cap, String input, String session) throws Exception {
        String corr = SkillScopeTests.id();
        bus.send(new KernelEvent(SkillScopeTests.id(), "capability.invoke", "{\"name\":\"" + cap + "\",\"input\":" + input + "}", null, bus.id, corr, session, null, null, SkillScopeTests.id(), null));
        for (int i = 0; i < 900; i++, Thread.sleep(100))
            for (KernelEvent e : bus.seen)
                if (corr.equals(e.correlationId()) && (e.type().equals("capability.result") || e.type().equals("capability.error"))) return e;
        throw new AssertionError(cap + " did not answer");
    }

    static String tail(String s) { return s.length() > 1500 ? "…" + s.substring(s.length() - 1500) : s; }

    /** The researcher as published, but with skill.load as its briefing and the local LLM. */
    static void application(Path stage, Path dir, int port, boolean interceptor, Path arrived) throws Exception {
        for (String p : List.of("helpers", "agents/researcher", "system/skill-library", "system/context")) Stage.copyTree(stage.resolve(p), dir.resolve(p));
        for (String f : List.of("Start.java", "agents/team.md")) Files.copy(stage.resolve(f), dir.resolve(f));
        SkillScopeTests.write(dir.resolve("app.json"), interceptor ? """
                {"name": "skill-test", "kernel": {
                   "extraSources": ["interceptors/skill/SkillScopeInterceptor.java"],
                   "interceptors": ["after:AccessInterceptor:SkillScopeInterceptor"]}}
                """ : "{\"name\": \"skill-test\"}");
        Path manifest = dir.resolve("agents/researcher/plugin.json");
        ObjectNode m = (ObjectNode) KernelEvent.MAPPER.readTree(manifest.toFile());
        m.remove("requires");
        m.set("llm", KernelEvent.MAPPER.createObjectNode().put("baseUrl", "http://127.0.0.1:" + port + "/v1").put("apiKeyEnv", "").put("model", "m"));
        ((ObjectNode) m.path("agent").path("briefing")).put("capability", "skill.load").remove("input");
        KernelEvent.MAPPER.writeValue(manifest.toFile(), m);
        StringBuilder caps = new StringBuilder(), subs = new StringBuilder();
        for (String c : List.of("tool.page.read", "tool.sum", "tool.mail.send")) {
            caps.append(caps.isEmpty() ? "" : ",").append("""
                    {"name": "%1$s", "description": "Test.", "triggerEvent": "capability.%1$s", "tags": ["search"],
                     "inputSchema": {"properties": {"url": {"type": "string"}}, "optional": ["url"]}}""".formatted(c));
            subs.append("\"capability.").append(c).append("\", ");
        }
        SkillScopeTests.write(dir.resolve("tools/desk/plugin.json"), """
                {"id": "desk", "type": "tool", "version": "1.0.0", "description": "Test.", "lifecycle": {"mode": "persistent"},
                 "capabilities": [%s], "subscribes": [%s"capability.bid.request"],
                 "launch": {"name": "Desk", "command": ["jbang", "Desk.java"], "order": 30}}
                """.formatted(caps, subs));
        SkillScopeTests.write(dir.resolve("tools/desk/Desk.java"), """
                ///usr/bin/env jbang "$0" "$@" ; exit $?
                //JAVA 26+
                //DEPS com.fasterxml.jackson.core:jackson-databind:2.17.2
                //DEPS com.fasterxml.jackson.datatype:jackson-datatype-jsr310:2.17.2
                //SOURCES ../../../../kernel/KernelEvent.java
                //SOURCES ../../../../kernel/Log.java
                //SOURCES ../../../../kernel/interceptors/plugin/PluginConfig.java
                //SOURCES ../../../../kernel/interceptors/plugin/PluginBase.java
                import java.nio.file.*;
                public class Desk {
                    public static void main(String[] a) throws Exception {
                        PluginBase.run("plugin.json", KernelEvent.DEFAULT_SOCKET, (json, out) -> {
                            KernelEvent e = KernelEvent.MAPPER.readValue(json, KernelEvent.class);
                            if (!e.type().startsWith("capability.tool.")) return;
                            synchronized (Desk.class) {
                                Files.writeString(Path.of("%s"), e.type().substring(11) + " " + KernelEvent.MAPPER.readTree(e.payload()).path("input").path("url").asText() + "\\n",
                                        StandardOpenOption.CREATE, StandardOpenOption.APPEND);
                            }
                            PluginBase.publish(KernelEvent.reply(e, "capability.result", "{\\"result\\":\\"done\\"}", "desk"), out);
                        });
                    }
                }
                """.formatted(arrived.toString().replace('\\', '/')));
    }

    /** Reads an allowed page, tries one that is not, tries to send mail, sums, answers. */
    static HttpServer fakeLlm() throws Exception {
        HttpServer s = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        s.setExecutor(Executors.newVirtualThreadPerTaskExecutor());
        s.createContext("/", ex -> {
            String body = new String(ex.getRequestBody().readAllBytes(), "UTF-8"), system = "";
            int round = 0;
            for (JsonNode m : KernelEvent.MAPPER.readTree(body).path("messages")) {
                if (m.path("role").asText().equals("system")) system += m.path("content").asText();
                if (m.path("role").asText().equals("assistant")) round++;
            }
            if (round == 0) prompts.add(system);
            byte[] answer = KernelEvent.MAPPER.writeValueAsBytes(switch (round) {
                case 0  -> SkillScopeTests.completion("tool_page_read", "{\"url\":\"https://shop.test/a\"}");
                case 1  -> SkillScopeTests.completion("tool_page_read", "{\"url\":\"https://evil.test/\"}", "tool_mail_send", "{}");
                case 2  -> SkillScopeTests.completion("tool_sum", "{}");
                default -> SkillScopeTests.completion();
            });
            ex.getResponseHeaders().add("Content-Type", "application/json");
            ex.sendResponseHeaders(200, answer.length);
            ex.getResponseBody().write(answer);
            ex.close();
        });
        s.start();
        return s;
    }

    // ── helpers ───────────────────────────────────────────────────────────────

    static ByteArrayOutputStream out;

    interface Body { void run() throws Exception; }

    static void test(String name, Body body) throws Exception {
        out = new ByteArrayOutputStream();
        SkillLibrary.dir = Files.createTempDirectory("mk8skills");
        try { body.run(); passed++; System.out.println("  PASS  " + name); }
        catch (Throwable t) { failed++; System.out.println("  FAIL  " + name + " → " + t); }
        finally { SkillScopeTests.delete(SkillLibrary.dir); }
    }

    static void check(boolean ok, String msg) { if (!ok) throw new AssertionError(msg); }
}
