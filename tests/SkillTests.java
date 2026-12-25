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
 * not allow; a tool of the test writes down every call that reached it. And how a skill is born: the published
 * troubleshooter and skill-writer turn a need that repeats into one candidate, with their LLM scripted.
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
        test("proposed: one candidate per need, used by nobody",                   SkillTests::proposed);
        test("proposed: what is not a skill, or tells about the request, is refused", SkillTests::badProposals);
        test("a proposal refused by the owner does not come back; a suspended one may", SkillTests::refusedByOwner);
        test("many proposals at once for a need: one candidate",                  SkillTests::together);
        test("the manifests agree: who may be proposed for, who may propose",       SkillTests::manifests);
        if (!List.of(args).contains("--unit")) {
            test("real system: the agent gets the skill and is held to it",       () -> real(true));
            test("real system without the interceptor: no skill, works as before", () -> real(false));
            test("real system: a need that repeats becomes one candidate",        SkillTests::born);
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
            for (String f : List.of("minThemeWords", "maxChars", "allowOnly", "neverAllow", "minCases", "proposeFor", "catalogTimeoutMs")) {
                ObjectNode bad = good.deepCopy();
                bad.remove(f);
                try { SkillLibrary.configure(bad); check(false, "accepted without " + f); }
                catch (IllegalArgumentException e) { check(e.getMessage().contains(f), e.getMessage()); }
            }
        } finally { SkillLibrary.configure(good); }
    }

    // ── a skill proposed by an agent ──────────────────────────────────────────

    static final String REQUEST = "Quanto custa em reais o Teclado Lumen de US$ 149 em https://www.lojaexemplo.com/p/77?";
    static final String CASES = """
            cases:
              - { task: "Qual o valor local deste livro?", contains: ["cotação"] }
              - { task: "Converta o preço desta passagem.", contains: ["cotação"] }
              - { task: "Quanto sai este curso na minha moeda?", contains: ["cotação"] }
            """;

    static JsonNode catalog() throws Exception {
        return KernelEvent.MAPPER.readTree("""
                [{"capability":"tool.page.read","provider":"a","type":"tool"},{"capability":"tool.sum","provider":"a","type":"tool"},
                 {"capability":"agent.research","provider":"researcher","type":"agent"}]""");
    }

    static Map<String, Object> propose(String text) throws Exception { return SkillLibrary.propose(text, REQUEST, catalog(), out); }

    static void proposed() throws Exception {
        var one = propose(PRICE + CASES);
        check(one.get("status").equals("candidate") && one.get("existing").equals(false), "" + one);
        check(out.toString("UTF-8").contains("skill.proposed"), "announced");
        check(!load("researcher", "preço do produto em outra moeda", true).containsKey("skill"), "nobody receives a candidate");
        var again = propose((PRICE + CASES).replace("preço de produto em outra moeda", "Preços de um produto em outras moedas"));
        check(again.get("existing").equals(true) && again.get("id").equals(one.get("id")) && SkillLibrary.list("").size() == 1, "the same need: " + again);
        var got = SkillLibrary.get("" + one.get("id"), 0);
        check(got.get("text").equals(PRICE + CASES) && ("" + got.get("status")).contains("candidate"), "" + got);
        SkillLibrary.add(PRICE.getBytes("UTF-8"));
        check(SkillLibrary.list("candidate").isEmpty() && SkillLibrary.list("active").size() == 1, "the owner's own takes its place");
        check(propose(PRICE + CASES).get("status").equals("active"), "an active one: nothing written");
    }

    static void badProposals() throws Exception {
        String good = PRICE + CASES;
        Map<String, String> bad = new LinkedHashMap<>();
        bad.put(PRICE, "cases");
        bad.put(good.replace("contains: [\"cotação\"]", "contains: []"), "cases");
        bad.put(good.replace("tool.sum", "tool.invented"), "tool.invented");
        bad.put(good.replace("agent: researcher", "agent: coder"), "not installed");
        bad.put(good.replace("agent: researcher", "agent: assistant"), "may be proposed for");
        bad.put(good.replace("tool.sum", "tool.plugin.install"), "tool.plugin.install");
        bad.put(good.replace("Calcule a conversão", "Calcule a conversão de 149"), "149");
        bad.put(good.replace("deste livro", "deste teclado Lumen"), "Lumen");
        bad.put(good.replace("https://shop.test/*", "https://lojaexemplo.com/*"), "lojaexemplo.com");
        for (var b : bad.entrySet())
            try { propose(b.getKey()); check(false, "accepted, expected: " + b.getValue()); }
            catch (IllegalArgumentException e) { check(e.getMessage().contains(b.getValue()), "'" + b.getValue() + "' not in: " + e.getMessage()); }
        check(SkillLibrary.list("").isEmpty(), "nothing written");
        check(SkillLibrary.particulars("Mande para ana@exemplo.com o Resumo 7. Depois avise", "ana@exemplo.com resumo 7 depois").equals(List.of("ana@exemplo.com", "Resumo")),
                "an e-mail, a name; not one digit, nor a word that opens a sentence");
    }

    static void refusedByOwner() throws Exception {
        String id = "" + propose(PRICE + CASES).get("id");
        check(SkillLibrary.block(id, "não quero", out).get("status").equals("refused"), "a candidate is refused");
        check(propose(PRICE + CASES).get("status").equals("refused") && SkillLibrary.list("").size() == 1, "and stays so");
        SkillLibrary.add(PRICE.getBytes("UTF-8"));                       // the owner's own word stands above
        SkillLibrary.block(id, "respondeu errado", out);
        check(SkillLibrary.list("suspended").size() == 1, "an active one is suspended");
        check(propose(PRICE + CASES).get("status").equals("refused"), "the owner's no still stands");
        SkillLibrary.dir = SkillLibrary.dir.resolve("other");
        SkillLibrary.add(PRICE.getBytes("UTF-8"));
        SkillLibrary.block(id, "respondeu errado", out);
        var next = propose(PRICE + CASES);
        check(next.get("status").equals("candidate") && next.get("version").equals(2), "after a suspension, a new version may be proposed: " + next);
    }

    static void together() throws Exception {
        try (var pool = Executors.newVirtualThreadPerTaskExecutor()) {
            List<Future<Map<String, Object>>> all = new ArrayList<>();
            for (int i = 0; i < 20; i++) all.add(pool.submit(() -> propose(PRICE + CASES)));
            int written = 0;
            for (var f : all) if (f.get().get("existing").equals(false)) written++;
            check(written == 1 && SkillLibrary.list("").size() == 1, written + " written");
        }
    }

    static void manifests() throws Exception {
        JsonNode lib = KernelEvent.MAPPER.readTree(Path.of("system/skill-library/plugin.json").toFile());
        for (JsonNode c : lib.path("capabilities")) if (c.path("name").asText().equals("skill.propose")) {
            check(c.path("allowedCallers").toString().equals("[\"skill-writer\"]"), "only the writer proposes");
            String said = c.path("inputSchema").path("properties").path("skill").path("description").asText();
            for (String a : SkillLibrary.proposeFor) check(said.contains(a), a + " is not in the description");
        }
        for (JsonNode c : lib.path("capabilities")) check(lib.path("subscribes").toString().contains("\"" + c.path("triggerEvent").asText() + "\""), c.path("name") + " is not subscribed");
        JsonNode writer = KernelEvent.MAPPER.readTree(Path.of("agents/skill-writer/plugin.json").toFile());
        Set<String> tags = new HashSet<>();
        writer.path("agent").path("toolTags").forEach(t -> tags.add(t.asText()));
        Set<String> tools = new TreeSet<>();
        for (JsonNode c : lib.path("capabilities")) for (JsonNode t : c.path("tags")) if (tags.contains(t.asText())) tools.add(c.path("name").asText());
        check(tools.equals(Set.of("skill.get", "skill.propose")), "the writer's only tools: " + tools);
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
        system(List.of("agents/researcher"), List.of("tool.page.read", "tool.sum", "tool.mail.send"), interceptor, fakeLlm(), true,
                (bus, arrived, dir) -> { if (interceptor) held(bus, arrived); else asBefore(bus, arrived); });
    }

    interface Trial { void run(SkillScopeTests.Observer bus, Path arrived, Path dir) throws Exception; }

    /** A real MK8 with these agents, the library, the context and a tool with these capabilities. */
    static void system(List<String> agents, List<String> tools, boolean interceptor, HttpServer llm, boolean withSkill, Trial trial) throws Exception {
        Path stage = Path.of("").toAbsolutePath(), mk8 = stage.getParent().getParent(), tmp = Files.createTempDirectory("mk8skill");
        String app = "skill-test-" + ProcessHandle.current().pid();
        Path dir = mk8.resolve("projects").resolve(app), arrived = tmp.resolve("arrived.txt");
        prompts.clear();
        Process boot = null;
        boolean ok = false;
        try {
            application(stage, dir, llm.getAddress().getPort(), interceptor, arrived, agents, tools);
            if (withSkill) {
                Files.writeString(dir.resolve("price.yaml"), PRICE);
                Process add = new ProcessBuilder(Jbang.cmd("jbang", "SkillLibrary.java", "--add", dir.resolve("price.yaml").toString()))
                        .directory(dir.resolve("system/skill-library").toFile()).redirectErrorStream(true).start();
                String said = new String(add.getInputStream().readAllBytes(), "UTF-8");
                check(add.waitFor() == 0 && Files.exists(dir.resolve("data/skills/preco-de-produto-em-outra-moeda/v1.yaml")), "the documented command: " + said);
            }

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
                trial.run(bus, arrived, dir);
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

    /** Four similar requests, then one of another kind: the third writes, the writer corrects itself, one candidate. */
    static void born() throws Exception {
        List<String> called = new CopyOnWriteArrayList<>();                 // the tools each LLM asked for, in order
        system(List.of("agents/troubleshooter", "agents/skill-writer", "agents/researcher"), List.of("tool.sum", "tool.registry.search", "tool.page.read"),
                true, scriptedLlm(called), false, (bus, arrived, dir) -> {
            String[] goals = {"Quanto custa em reais o Teclado Lumen de US$ 149?", "Converta o preço do livro Aurora, 32 euros",
                              "Preço em reais da Cadeira Norte de 210 libras?", "E o Abajur Delta de 87 dólares, quanto dá?"};
            Path index = dir.resolve("data/skills/index.json");
            for (int i = 0; i < goals.length; i++) {
                called.clear();
                KernelEvent r = ask(bus, "agent.troubleshoot", KernelEvent.MAPPER.writeValueAsString(Map.of("kind", "request", "goal", goals[i])), "tg-" + i);
                check(r.type().equals("capability.result") && r.payload().contains("OUTCOME: resolved"), "" + r);
                check((Files.exists(index) && KernelEvent.MAPPER.readTree(index.toFile()).size() == 1) == (i >= 2), "after request " + (i + 1) + ": " + called);
                if (i == 2) check(called.equals(List.of("tool_sum", "context_save", "tool_registry_search", "skill_list", "agent_skill_write",
                        "skill_propose", "skill_propose")), "the third looks for a plugin, then has it written, corrected once: " + called);
                if (i == 3) check(called.equals(List.of("tool_sum", "context_save", "skill_list", "agent_skill_write", "skill_propose", "skill_propose")),
                        "even an agent that asks again gets the same candidate: " + called);
            }
            JsonNode all = KernelEvent.MAPPER.readTree(ask(bus, "skill.list", "{}", null).payload()).path("result").path("skills");
            check(all.size() == 1 && all.path(0).path("status").asText().equals("candidate") && all.path(0).path("version").asInt() == 1, "" + all);
            String text = Files.readString(dir.resolve("data/skills").resolve(all.path(0).path("id").asText()).resolve("v1.yaml"));
            SkillLibrary.check(text.getBytes("UTF-8"));
            for (String g : goals) check(SkillLibrary.particulars(g, text).isEmpty(), "nothing of '" + g + "'");
            check(ask(bus, "skill.propose", "{\"skill\":\"x\",\"request\":\"y\"}", null).payload().contains("allowedCallers"), "only the writer proposes");
            check(ask(bus, "agent.skill.write", "{\"theme\":\"x\",\"goal\":\"y\",\"path\":\"z\"}", null).payload().contains("allowedCallers"), "only two agents ask the writer");
            System.out.println("        4 similar requests: 1 candidate, with nothing of them");
        });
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

    /** The agents as published, but with the local LLM and, whoever has a briefing, skill.load as it. */
    static void application(Path stage, Path dir, int port, boolean interceptor, Path arrived, List<String> agents, List<String> tools) throws Exception {
        for (String p : List.of("helpers", "system/skill-library", "system/context")) Stage.copyTree(stage.resolve(p), dir.resolve(p));
        for (String p : agents) Stage.copyTree(stage.resolve(p), dir.resolve(p));
        for (String f : List.of("Start.java", "agents/team.md")) Files.copy(stage.resolve(f), dir.resolve(f));
        SkillScopeTests.write(dir.resolve("app.json"), interceptor ? """
                {"name": "skill-test", "kernel": {
                   "extraSources": ["interceptors/skill/SkillScopeInterceptor.java"],
                   "interceptors": ["after:AccessInterceptor:SkillScopeInterceptor"]}}
                """ : "{\"name\": \"skill-test\"}");
        for (String a : agents) {
            Path manifest = dir.resolve(a).resolve("plugin.json");
            ObjectNode m = (ObjectNode) KernelEvent.MAPPER.readTree(manifest.toFile());
            m.remove("requires");
            m.set("llm", KernelEvent.MAPPER.createObjectNode().put("baseUrl", "http://127.0.0.1:" + port + "/v1").put("apiKeyEnv", "").put("model", "m"));
            if (m.path("agent").path("briefing") instanceof ObjectNode b) b.put("capability", "skill.load").remove("input");
            KernelEvent.MAPPER.writeValue(manifest.toFile(), m);
        }
        StringBuilder caps = new StringBuilder(), subs = new StringBuilder();
        for (String c : tools) {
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

    /** What the two personas ask for, done to the letter: this proves the way between them, not how well a model writes. */
    static HttpServer scriptedLlm(List<String> called) throws Exception {
        return llm((system, results, tools) -> {
            boolean writer = system.contains("# Skill author");
            String last = results.isEmpty() ? "" : results.getLast();
            List<Object> next;
            if (writer) {
                next = switch (results.size()) {
                    case 0  -> call("skill_propose", Map.of("skill", PRICE.replace("https://shop.test/*", "https://shop.test/210*") + CASES, "request", "Cadeira Norte de 210 libras"));
                    case 1  -> last.contains("existing") ? null : call("skill_propose", Map.of("skill", PRICE + CASES, "request", "Cadeira Norte de 210 libras"));
                    default -> null;
                };
                if (next == null) return "OUTCOME: candidate\nGuardada: " + last;
            } else {
                String before = called.isEmpty() ? "" : called.getLast();
                next = switch (results.size()) {
                    case 0  -> call("tool_sum", Map.of());
                    case 1  -> call("context_save", Map.of("scope", "lessons", "counted", true, "content",
                            "gap preço de produto em outra moeda: no capability for it → tool.page.read (url) → tool.sum (values)"));
                    default -> before.equals("context_save") && last.contains("\"recurring\":true") ? call("tool_registry_search", Map.of("query", "currency price converter"))
                             : before.equals("tool_registry_search") || before.equals("context_save") && last.contains("\"repeated\":true") ? call("skill_list", Map.of())
                             : before.equals("skill_list") ? call("agent_skill_write", Map.of("theme", "preço de produto em outra moeda", "goal", "Cadeira Norte de 210 libras", "path", "tool.page.read → tool.sum"))
                             : null;
                };
                if (next == null) return "OUTCOME: resolved\nPronto.";
            }
            check(tools.contains((String) next.get(0)), next.get(0) + " is not offered to it: " + tools);
            called.add((String) next.get(0));
            return SkillScopeTests.completion((String) next.get(0), KernelEvent.MAPPER.writeValueAsString(next.get(1)));
        });
    }

    static List<Object> call(String tool, Map<String, ?> input) { return List.of(tool, input); }

    interface Script { Object answer(String system, List<String> results, Set<String> tools) throws Exception; }

    /** Reads an allowed page, tries one that is not, tries to send mail, sums, answers. */
    static HttpServer fakeLlm() throws Exception {
        return llm((system, results, tools) -> switch (results.size()) {
            case 0  -> { prompts.add(system); yield SkillScopeTests.completion("tool_page_read", "{\"url\":\"https://shop.test/a\"}"); }
            case 1  -> SkillScopeTests.completion("tool_page_read", "{\"url\":\"https://evil.test/\"}", "tool_mail_send", "{}");
            case 3  -> SkillScopeTests.completion("tool_sum", "{}");
            default -> SkillScopeTests.completion();
        });
    }

    /** A local LLM: the script sees the system prompt, the results so far and the tools offered. */
    static HttpServer llm(Script script) throws Exception {
        HttpServer s = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        s.setExecutor(Executors.newVirtualThreadPerTaskExecutor());
        s.createContext("/", ex -> {
            int status = 200;
            byte[] answer;
            try {
                JsonNode body = KernelEvent.MAPPER.readTree(ex.getRequestBody().readAllBytes());
                StringBuilder system = new StringBuilder();
                List<String> results = new ArrayList<>();
                Set<String> tools = new TreeSet<>();
                for (JsonNode m : body.path("messages")) {
                    if (m.path("role").asText().equals("system")) system.append(m.path("content").asText());
                    if (m.path("role").asText().equals("tool")) results.add(m.path("content").asText());
                }
                body.path("tools").forEach(t -> tools.add(t.path("function").path("name").asText()));
                Object said = script.answer(system.toString(), results, tools);
                if (said instanceof String text) {
                    ObjectNode c = KernelEvent.MAPPER.valueToTree(SkillScopeTests.completion());
                    ((ObjectNode) c.path("choices").path(0).path("message")).put("content", text);
                    said = c;
                }
                answer = KernelEvent.MAPPER.writeValueAsBytes(said);
            } catch (Throwable t) {
                System.out.println("        the scripted LLM stopped: " + t);
                status = 400;
                answer = "{}".getBytes();
            }
            ex.getResponseHeaders().add("Content-Type", "application/json");
            ex.sendResponseHeaders(status, answer.length);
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
