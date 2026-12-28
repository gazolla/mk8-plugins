///usr/bin/env jbang "$0" "$@" ; exit $?
//JAVA 26+
//SOURCES ../system/workflow/WorkflowEngine.java

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.fasterxml.jackson.databind.node.TextNode;
import java.io.*;
import java.nio.file.*;
import java.util.*;
import java.util.stream.*;

/**
 * PlanReaderTests — what the workflow does with the plan a model wrote: runs it, runs it corrected,
 * asks its author to confirm, or refuses it saying everything that is wrong. Every situation goes
 * through system.workflow.submit; then plans are damaged on purpose, and none may run changed.
 * Runs inside an MK8 staging app (scripts/Test.java), with no kernel.
 */
public class PlanReaderTests {

    static int passed = 0, failed = 0;

    static final String CATALOG = """
            [{"capability":"tool.fetch","tags":["web"],"inputSchema":{"required":["url"],"properties":{"url":{},"maxChars":{}}}},
             {"capability":"tool.draw","tags":["render"],"inputSchema":{"properties":{"content":{},"output":{},"pageFormat":{}}}},
             {"capability":"tool.code","tags":["compute"],"inputSchema":{"required":["code"],"properties":{"code":{}}}},
             {"capability":"tool.free","tags":[]},
             {"capability":"agent.write","type":"agent","tags":["background"],"inputSchema":{"required":["topic"],"properties":{"topic":{},"findings":{}}}},
             {"capability":"tool.mail.send","tags":["external"],"inputSchema":{"required":["to","body"],"properties":{"to":{},"subject":{},"body":{}}}}]""";
    static final String A = "{'id':'T1','capability':'tool.fetch','input':{'url':'btc'}}";
    static final String B = "{'id':'T2','capability':'tool.draw','input':{'content':'x','output':'a.png'}%s}";
    static final String OK = two(",'dependsOn':['T1']");
    static final String MAIL = "{'tasks':[{'id':'M','capability':'tool.mail.send','input':{'to':'ana@example.com','body':'Ela disse \\'ok\\', certo?'}}]}";
    /** The shape that failed in a real Kiwi: a chart's JSON, in Java code, in the JSON of the plan; one backslash short. */
    static final String CODE = "{'tasks':[" + A + ",{'id':'T2','capability':'tool.code','input':{'code':"
            + "'var vals = q.stream().collect(joining(\\',\\'));\\nvar spec = \\'{~data~:{~values~:[\\' + vals + \\']},~mark~:{~type~:~line~}}\\';\\nIO.println(spec);'},'dependsOn':['T1']}]}";

    static String two(String more) { return "{'tasks':[" + A + "," + B.formatted(more) + "]}"; }
    static String q(String s) { return s.replace('\'', '"'); }

    public static void main(String[] args) throws Exception {
        WorkflowEngine.isAgent = id -> true;
        WorkflowEngine.providers = dag -> null;
        WorkflowEngine.authorize = (who, dag, approval) -> { asked = dag; return null; };
        JsonNode catalog = KernelEvent.MAPPER.readTree(CATALOG);
        WorkflowEngine.planCatalog = () -> catalog;
        WorkflowEngine.store = WorkflowStore.open(Files.createTempDirectory("mk8plan").resolve("workflows.db"));

        System.out.println("— as written");
        runs("a good plan is untouched", OK, OK);
        runs("a plan with labels is untouched", two(",'dependsOn':['T1'],'description':'desenha T1'"), two(",'dependsOn':['T1'],'description':'desenha T1'"));
        runs("a mail with a label goes", MAIL.replace("'M',", "'M','name':'aviso',"), MAIL.replace("'M',", "'M','name':'aviso',"));

        System.out.println("— writing, corrected");
        runs("one backslash missing before a quote, in code", CODE.replace("[\\'", "['"), CODE);
        runs("fences and words around", "Aqui:\n```json\n" + OK + "\n```\nPronto.", OK);
        runs("words around, no fences", "Plano: " + OK + " ok?", OK);
        runs("only the list of tasks", "[" + A + "]", "{'tasks':[" + A + "]}");
        runs("a single task", A, "{'tasks':[" + A + "]}");
        runs("a comma before the bracket", OK.replace("]}]}", "]},]}"), OK);
        runs("a line break inside a text", OK.replace("'btc'", "'btc\nhoje'"), OK.replace("'btc'", "'btc\\nhoje'"));
        runs("one bracket too many", OK + "}", OK);
        runs("one closing bracket missing", OK.substring(0, OK.length() - 1), OK);
        runs("a regex without its backslash", OK.replace("btc", "\\d+"), OK.replace("btc", "\\\\d+"));

        System.out.println("— writing, not guessed");
        refused("cut in the middle", OK.substring(0, 120), "breaks at task 2");
        refused("two plans", OK + "\n" + OK, "more than one");
        refused("no JSON", "Não consegui montar o plano.", "no JSON");
        refused("an empty list", "{'tasks':[]}", "tasks");
        refused("a field twice", OK.replace("'id':'T2',", "'id':'T2','id':'T3',"), "the field 'id' twice");
        refused("two corrections possible", OK.replace("'btc'", "'btc''"), "possible");
        refused("the place is told", CODE.replace("[\\'", "['").replace("(spec);'", "(spec);"), "task 2 (T2), field input.code");
        confirm("a stray quote in a text", OK.replace("'btc'", "'bt'c'"), null);

        System.out.println("— contract, corrected");
        for (String f : List.of("depends", "depends_on", "DependsOn", "dependencies", "after", "needs"))
            runs("dependsOn written " + f, two(",'" + f + "':['T1']"), OK);
        runs("dependsOn as a text", two(",'dependsOn':'T1'"), OK);
        runs("dependsOn t1 for T1", two(",'dependsOn':['t1']"), OK);
        runs("an output used, not declared", two("").replace("'x'", "'{{T1.output.result}}'"), OK.replace("'x'", "'{{T1.output.result}}'"));
        runs("the same task twice", "{'tasks':[" + A + "," + A + "]}", "{'tasks':[" + A + "]}");
        runs("tool_draw for tool.draw", OK.replace("tool.draw", "tool_draw"), OK);
        runs("input as a text", OK.replace("{'url':'btc'}", "'{\\'url\\':\\'btc\\'}'"), OK);
        runs("input page_format", OK.replace("'output'", "'page_format':'A4','output'"), OK.replace("'output'", "'pageFormat':'A4','output'"));
        runs("onFailure as a text", two(",'onFailure':'retry'"), two(",'onFailure':{'action':'retryTask'}"));
        runs("a capability that declares no fields takes any", "{'tasks':[{'id':'F','capability':'tool.free','input':{'x':1}}]}", "{'tasks':[{'id':'F','capability':'tool.free','input':{'x':1}}]}");

        System.out.println("— contract, refused");
        refused("two tasks, one id", OK.replace("'T2'", "'T1'"), "two different tasks have the id T1");
        refused("an unknown dependency", two(",'dependsOn':['T9']"), "unknown task T9");
        refused("a cycle", OK.replace("'btc'}", "'btc'},'dependsOn':['T2']"), "cycle");
        refused("a cycle made by the outputs used", OK.replace("'btc'", "'{{T2.output.result}}'"), "cycle");
        refused("its own output", OK.replace("'x'", "'{{T2.output.result}}'"), "own output");
        refused("the output of nobody", OK.replace("'x'", "'{{T7.output.result}}'"), "not a task");
        refused("a capability that does not exist", OK.replace("tool.draw", "tool.drawn"), "no provider for tool.drawn");
        refused("no capability", OK.replace("'capability':'tool.draw',", ""), "no 'capability'");
        refused("a field the tool does not have", OK.replace("'output'", "'arquivo'"), "it takes content, output, pageFormat");
        refused("a required field missing", OK.replace("'url'", "'maxChars'"), "needs 'url'");
        refused("an unknown policy", two(",'onFailure':{'action':'explode'}"), "fail, retryTask, skipTask");
        refused("maxAttempts 0", two(",'onFailure':{'action':'retryTask','maxAttempts':0}"), "1 or more");
        refused("a condition the engine does not know", two(",'when':{'hour':7}"), "unknown field 'when'");
        refused("id misspelt", OK.replace("'id':'T1'", "'zd':'T1'"), "no 'id'");
        String many = refused("everything at once", two(",'dependsOn':['T9'],'onFailure':{'action':'x'}").replace("'url'", "'tema'"), "T9");
        check("  … four problems, numbered", many.contains("4) "), many);

        System.out.println("— work handed to a colleague (the agent makes a one-task plan of the call)");
        String job = "{'tasks':[{'id':'write','capability':'agent.write','input':{'topic':'btc','tone':'leve'}}]}";
        runs("a field an agent does not declare reaches it, as in a direct call", job, job);
        String wrote = refused("what an agent needs is still asked for", job.replace("'topic'", "'about'"), "needs 'topic'");
        check("  … a model that wrote the plan is told to submit it again", wrote.contains("call system.workflow.submit again"), wrote);
        String called = submitRaw(q(job.replace("'topic'", "'about'")), "");
        check("  … one that called the colleague, to repeat its own call", called.contains("needs \"topic\"") && called.contains("make the same call again")
                && !called.contains("system.workflow.submit"), called);
        JsonNode mine = KernelEvent.MAPPER.readTree(Path.of("system/workflow/plugin.json").toFile()).path("capabilities");
        for (JsonNode c : mine) {
            JsonNode dag = c.path("inputSchema").path("properties").path("dag");
            if (!dag.isMissingNode()) check("  " + c.path("name").asText() + " takes the plan as written, to repair it",
                    dag.path("type").toString().equals("[\"object\",\"string\"]"), dag.toString());
        }

        System.out.println("— the outside world");
        runs("a good mail goes", MAIL, MAIL);
        confirm("a mail repaired is not sent", MAIL.replace("\\'ok", "'ok"), null);
        confirm("nor one with a field that has no effect", MAIL.replace("'M',", "'M','approve':'ask first',"), MAIL);
        confirm("nor one whose order was completed", "{'tasks':[" + A + "," + MAIL.substring(10, MAIL.length() - 2).replace("'Ela", "'{{T1.output.result}} Ela") + "]}", null);

        System.out.println("— approvals, catalog, routines");
        reply = submit(two(",'depends':['T1']"), ",\"approvalId\":\"ap1\"");
        check("an approved plan is never changed: refused", error() && reply.contains("approved") && started() == null, reply);
        reply = submit(OK, ",\"approvalId\":\"ap1\"");
        check("an approved plan with no slip runs as approved", !error() && KernelEvent.MAPPER.readTree(q(OK)).equals(asked), reply);
        WorkflowEngine.planCatalog = () -> null;
        runs("no catalog: names are not checked", OK.replace("tool.draw", "tool.new"), OK.replace("tool.draw", "tool.new"));
        refused("no catalog: broken JSON is not guessed", OK.substring(0, OK.length() - 1), "breaks at");
        WorkflowEngine.planCatalog = () -> catalog;
        reply = call("routine.save", "\"name\":\"grafico\",\"at\":\"08:00\",\"dag\":" + q(two(",'depends':['T1']")));
        check("a routine is saved corrected, and says so", !error() && reply.contains("repaired")
                && KernelEvent.MAPPER.readTree(WorkflowEngine.store.routine("grafico").orElseThrow().dagJson()).equals(KernelEvent.MAPPER.readTree(q(OK))), reply);
        reply = call("routine.save", "\"name\":\"torta\",\"at\":\"08:00\",\"dag\":" + q(two(",'dependsOn':['T9']")));
        check("a routine with a problem is not saved", error() && reply.contains("T9") && !reply.contains("system.workflow.submit") && WorkflowEngine.store.routine("torta").isEmpty(), reply);
        check("a stored plan is read as before (recovery)", WorkflowEngine.parseTasks(KernelEvent.MAPPER.readTree(q(two(",'depends':['T1']")))).size() == 2, "");
        check("{{ T-1.output.result }} is filled in", bound().equals("42"), bound());

        System.out.println("— damaged on purpose");
        damage(catalog);
        System.out.println("\n" + passed + " passed, " + failed + " failed");
        System.exit(failed == 0 ? 0 : 1);
    }

    // ── One situation ─────────────────────────────────────────────────────────

    static String reply = "";
    static JsonNode asked;
    static ByteArrayOutputStream bus;

    static void runs(String name, String given, String want) throws Exception {
        reply = submit(given, "");
        JsonNode dag = started();
        boolean same = dag != null && dag.equals(KernelEvent.MAPPER.readTree(q(want)));
        boolean changed = !given.equals(want) && !given.equals(OK);
        check(name, !error() && same && (!changed || silent(given) || reply.contains("repaired")), reply + " " + dag);
    }
    /** Accepted without a word: the same plan for any JSON reader that tolerates it. */
    static boolean silent(String given) { return given.contains(",]") || given.contains("\n"); }

    static String refused(String name, String given, String says) throws Exception {
        reply = submit(given, "");
        check(name, error() && reply.contains(q(says)) && reply.contains("othing was started") && started() == null, reply);
        return reply;
    }

    static void confirm(String name, String given, String want) throws Exception {
        reply = submit(given, "");
        int at = reply.indexOf("{\"tasks\"");
        boolean good = at >= 0 && (want == null || KernelEvent.MAPPER.readTree(reply.substring(at)).equals(KernelEvent.MAPPER.readTree(q(want))));
        check(name, error() && good && started() == null, reply);
        if (!good) return;
        JsonNode corrected = KernelEvent.MAPPER.readTree(reply.substring(at));
        reply = submitRaw(corrected.toString(), "");
        check("  … and runs once confirmed", !error() && corrected.equals(started()), reply);
    }

    /** As the agent does: the DAG as text. */
    static String submit(String dag, String more) throws Exception { return submitRaw(KernelEvent.MAPPER.writeValueAsString(q(dag)), more); }
    static String submitRaw(String dag, String more) throws Exception { return call("submit", "\"dag\":" + dag + more); }

    static String call(String op, String input) throws Exception {
        bus = new ByteArrayOutputStream();
        asked = null;
        WorkflowEngine.workflows.clear();
        WorkflowEngine.held.clear();
        WorkflowEngine.handle(KernelEvent.MAPPER.writeValueAsString(KernelEvent.withCorrelation("capability.system.workflow." + op,
                "{\"name\":\"system.workflow." + op + "\",\"input\":{" + input + "}}", "assistant", "sub", "s1")), bus);
        JsonNode p = KernelEvent.MAPPER.readTree(answer().path("payload").asText());
        return p.has("reason") ? p.path("reason").asText() : p.path("result").asText();
    }

    static JsonNode answer() throws Exception {
        return events().stream().filter(e -> "sub".equals(e.path("correlationId").asText())).findFirst().orElseThrow();
    }
    static boolean error() throws Exception { return answer().path("type").asText().equals("capability.error"); }

    /** The DAG that started, or null. */
    static JsonNode started() throws Exception {
        if (WorkflowEngine.workflows.isEmpty()) return null;
        String id = WorkflowEngine.workflows.keySet().iterator().next();
        for (var row : WorkflowEngine.store.running()) if (row.workflowId().equals(id)) return KernelEvent.MAPPER.readTree(row.dagJson());
        return null;
    }

    static List<JsonNode> events() throws Exception {
        List<JsonNode> all = new ArrayList<>();
        var in = new ByteArrayInputStream(bus.toByteArray());
        for (String f; (f = KernelEvent.readFrame(in)) != null; ) all.add(KernelEvent.MAPPER.readTree(f));
        return all;
    }

    static String bound() throws Exception {
        var tasks = WorkflowEngine.parseTasks(KernelEvent.MAPPER.readTree("{\"tasks\":[{\"id\":\"T-1\",\"capability\":\"x\"}]}"));
        tasks.get("T-1").output = "{\"result\":\"42\"}";
        return WorkflowEngine.resolveBindings(new WorkflowEngine.WorkflowState("w", "c", "s", "a", tasks), TextNode.valueOf("{{ T-1.output.result }}")).asText();
    }

    static void check(String what, boolean ok, String got) {
        System.out.println((ok ? "  PASS  " : "  FAIL  ") + what + (ok ? "" : ": " + got));
        if (ok) passed++; else failed++;
    }

    // ── Damage ────────────────────────────────────────────────────────────────

    /** Good plans, broken in random places (a fixed seed): what runs must be the plan as it was. */
    static void damage(JsonNode catalog) throws Exception {
        PlanReader reader = new PlanReader(catalog);
        List<JsonNode> plans = new ArrayList<>();
        for (String s : List.of(OK, CODE, two(",'dependsOn':['T1'],'onFailure':{'action':'retryTask','maxAttempts':2}"),
                OK.replace("'x'", "'C:\\\\temp\\\\novo \\'x\\''"), OK.replace("'x'", "'{\\'data\\':[{\\'a\\':\\'x\\'}],\\'mark\\':\\'bar\\'}'")))
            plans.add(KernelEvent.MAPPER.readTree(q(s)));
        // damage → the least share of it that must come back on its own (measured well above these)
        Map<String, Integer> least = new LinkedHashMap<>();
        least.put("backslash lost", 50); least.put("quote lost", 85); least.put("comma or colon lost", 95); least.put("bracket lost", 70);
        least.put("bracket doubled", 90); least.put("stray quote", 0); least.put("two backslashes lost", 0); least.put("cut", 0);
        for (var d : least.entrySet()) {
            int n = 0, right = 0, wrong = 0;
            String example = "";
            for (int p = 0; p < plans.size(); p++) for (int z = 0; z < 20; z++) {
                String good = plans.get(p).toString(), bad = damaged(good, d.getKey(), new Random(p * 1000L + z));
                if (bad == null) continue;
                var r = reader.read(TextNode.valueOf(bad));
                n++;
                if (r.status() != PlanReader.Status.RUN) continue;
                if (plans.get(p).equals(r.dag())) right++;
                else if (!r.repairs().isEmpty()) { wrong++; example = bad; }
            }
            check(d.getKey() + ": " + right + " of " + n + " back, " + wrong + " run changed", wrong == 0 && n > 0 && right * 100 >= d.getValue() * n, example);
        }
    }

    static String damaged(String s, String how, Random r) {
        List<Integer> escapes = new ArrayList<>(), quotes = new ArrayList<>(), signs = new ArrayList<>(), text = new ArrayList<>();
        boolean in = false;
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            if (in && c == '\\') { if (s.charAt(i + 1) == '"') escapes.add(i); i++; }
            else if (c == '"') { quotes.add(i); in = !in; }
            else (in ? text : signs).add(i);
        }
        List<Integer> at = switch (how) {
            case "backslash lost", "two backslashes lost" -> escapes;
            case "quote lost" -> quotes;
            case "comma or colon lost" -> signs.stream().filter(i -> ",:".indexOf(s.charAt(i)) >= 0).toList();
            case "bracket lost", "bracket doubled" -> signs.stream().filter(i -> "{}[]".indexOf(s.charAt(i)) >= 0).toList();
            default -> text;
        };
        if (at.isEmpty()) return null;
        int i = at.get(r.nextInt(at.size()));
        return switch (how) {
            case "bracket doubled" -> s.substring(0, i) + s.charAt(i) + s.substring(i);
            case "stray quote" -> s.substring(0, i) + "\"" + s.substring(i);
            case "cut" -> s.substring(0, Math.min(i, s.length() - 3));
            case "two backslashes lost" -> {
                int j = at.get(r.nextInt(at.size()));
                yield i == j ? null : new StringBuilder(s).deleteCharAt(Math.max(i, j)).deleteCharAt(Math.min(i, j)).toString();
            }
            default -> s.substring(0, i) + s.substring(i + 1);
        };
    }
}
