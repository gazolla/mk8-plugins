///usr/bin/env jbang "$0" "$@" ; exit $?
//JAVA 26+
//SOURCES ../tools/tool-compute/ComputeTool.java
//SOURCES ../tools/tool-filesystem/FileSystemTool.java
//SOURCES ../tools/tool-render/RenderTool.java
//SOURCES ../helpers/JsonFile.java

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import java.nio.file.*;
import java.util.*;

/**
 * JsonFileTests — a .json a model writes: what surrounds the JSON is left out and told, anything with
 * no single reading is written as it came and told, and a valid file is never touched. Then the same
 * through the three tools. Runs inside an MK8 staging app (scripts/Test.java), with no kernel.
 */
public class JsonFileTests {

    static int passed = 0, failed = 0;
    static final String J = "{\n  \"a\": [1, 2],\n  \"b\": \"x {y} [z]\"\n}";

    static void check(String name, boolean ok, String got) {
        if (ok) { passed++; System.out.println("  PASS  " + name); }
        else { failed++; System.out.println("  FAIL  " + name + ": " + got); }
    }

    /** Written exactly as it came; {@code told}: what the note must say ("" = no note). */
    static void same(String name, String file, String text, String told) {
        var c = JsonFile.check(file, text);
        check(name, c.text().equals(text) && (told.isEmpty() ? c.note().isEmpty() : c.note().contains(told)), c.toString());
    }

    static void cleaned(String name, String text, String json, String told) {
        var c = JsonFile.check("chart.vl.json", text);
        check(name, c.text().equals(json) && c.note().contains(told), c.toString());
    }

    public static void main(String[] args) throws Exception {
        System.out.println("— never touched");
        same("a valid object", "a.json", J, "");
        same("line breaks around it", "a.json", "\r\n" + J + "\r\n", "");
        same("a valid list", "a.json", "[1, {\"a\": 2}]", "");
        same("a single value", "a.json", "42", "");
        same("an empty file", "a.json", "", "");
        same("another kind of file", "notes.md", "n=3\n" + J, "");
        same("JSON Lines", "log.jsonl", "{\"a\":1}\n{\"a\":2}\n", "");
        same("no extension", "json", "n=3\n" + J, "");

        System.out.println("— only the JSON is written");
        cleaned("lines before", "dias=45\nmin: 2026-12-06 US$ 43042.39\n" + J + "\n", J, "dias=45");
        cleaned("lines after", J + "\nDone.\n", J, "Done.");
        cleaned("before and after", "one\n" + J + "\ntwo", J, "one … two");
        cleaned("a code fence", "```json\n" + J + "\n```\n", J, "```json");
        cleaned("a comment", "// not JSON\n" + J, J, "// not JSON");
        cleaned("text on the same line", "result: {\"a\":1}", "{\"a\":1}", "result:");
        cleaned("a list", "n=2\n[1, 2]", "[1, 2]", "n=2");
        cleaned("Windows line ends", "n=2\r\n" + J.replace("\n", "\r\n"), J.replace("\n", "\r\n"), "n=2");
        var upper = JsonFile.check("CHART.JSON", "n=2\n" + J);
        check("the extension in capitals", upper.text().equals(J), upper.toString());

        System.out.println("— no single reading: written as it came, and told");
        same("broken", "a.json", "{\"a\": [1, 2}", "not valid JSON");
        same("  … with the place", "a.json", "{\n\"a\": 1,\n\"b\": oops\n}", "line 3");
        same("broken after other lines", "a.json", "n=3\n{\"a\": oops}", "line 2");
        same("cut", "a.json", "n=3\n{\"a\": 1,\n", "ends before it is closed");
        same("two documents", "a.json", J + "\n" + J, "more than one");
        same("one document per line", "a.json", "{\"a\":1}\n{\"a\":2}\n", "more than one");
        same("a list and an object", "a.json", "[1, 2]\n" + J, "more than one");
        same("a bracket in the text", "a.json", "[INFO] start\n" + J, "not valid JSON");
        same("a lost opening bracket is not \"text around\"", "a.json", "\"x\": {\"a\":1}, \"y\": 2}", "not valid JSON");
        same("  … nor both", "a.json", "\"x\": {\"a\":1}, \"y\": 2", "not valid JSON");
        same("no JSON at all", "a.json", "n=3\nx=2", "not valid JSON");
        long t0 = System.nanoTime();
        same("a long broken text answers at once", "a.json", "[".repeat(200) + "{\"a\":1},".repeat(100_000), "not valid JSON");
        check("  … under 2 s", System.nanoTime() - t0 < 2_000_000_000L, (System.nanoTime() - t0) / 1_000_000 + " ms");

        System.out.println("— through the tools");
        String program = "IO.println(\"dias=45\");\nIO.println(\"{\\\"mark\\\":\\\"line\\\"}\");";
        String said = ComputeTool.compute(in("{\"output\":\"_t/chart.vl.json\"}").put("code", program), null);
        check("compute: the file has only the JSON", read("_t/chart.vl.json").equals("{\"mark\":\"line\"}"), read("_t/chart.vl.json"));
        check("  … the answer still shows it all, and says what was left out", said.contains("left out") && said.indexOf("dias=45") != said.lastIndexOf("dias=45"), said);
        said = ComputeTool.compute(in("{\"output\":\"_t/out.txt\"}").put("code", program), null);
        check("compute: another file gets everything, as before", read("_t/out.txt").contains("dias=45") && !said.contains("left out"), said);

        said = FileSystemTool.opWrite("_t/a.json", "note\n" + J);
        check("filesystem: the same", read("_t/a.json").equals(J) && said.contains("left out"), said);
        said = FileSystemTool.opWrite("_t/b.json", "{\"a\": oops}");
        check("filesystem: broken, as it came and told", read("_t/b.json").equals("{\"a\": oops}") && said.contains("not valid JSON"), said);
        said = FileSystemTool.opWrite("_t/a.md", "note\n" + J);
        check("filesystem: another file as before", read("_t/a.md").equals("note\n" + J) && !said.contains("JSON"), said);
        said = FileSystemTool.isolatedOp("steward", "write", "_t/a.json", "note\n" + J, "");
        check("filesystem: an isolated agent too", said.contains("left out"), said);

        Files.writeString(Workspace.ROOT.resolve("_t/bad.vl.json"), "dias=45\n{\"mark\":\"line\"}");
        String no = refused("{\"source\":\"_t/bad.vl.json\"}");
        check("render: names the file and what is wrong", no.contains("_t/bad.vl.json") && no.contains("dias=45") && no.contains("Nothing was rendered"), no);
        no = refused("{\"content\":\"{\\\"mark\\\": oops}\",\"kind\":\"vega-lite\",\"output\":\"x.png\"}");
        check("render: inline content too", no.contains("content") && no.contains("line 1") && no.contains("Nothing was rendered"), no);
        check("render: a valid one goes on", RenderTool.job(in("{\"source\":\"_t/chart.vl.json\"}"), null).kind().equals("vega-lite"), "refused");

        System.out.println("\n" + passed + " passed, " + failed + " failed");
        System.exit(failed == 0 ? 0 : 1);
    }

    static ObjectNode in(String json) throws Exception { return (ObjectNode) KernelEvent.MAPPER.readTree(json); }
    static String read(String f) throws Exception { return Files.readString(Workspace.ROOT.resolve(f)); }
    static String refused(String json) {
        try { return "accepted: " + RenderTool.job(in(json), null); } catch (Exception e) { return String.valueOf(e.getMessage()); }
    }
}
