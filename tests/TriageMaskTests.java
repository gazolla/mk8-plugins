///usr/bin/env jbang "$0" "$@" ; exit $?
//JAVA 26+
//SOURCES ../system/triage/TriagePlugin.java

import java.nio.file.*;
import java.util.*;

/**
 * TriageMaskTests — the triage hides the installation's secrets even though it does not receive
 * them: a plugin gets only the variables it declares, and a log line may show another plugin's.
 * Runs inside an MK8 staging app (scripts/Test.java).
 */
public class TriageMaskTests {

    static int failed = 0;

    public static void main(String[] args) throws Exception {
        Path dir = Files.createTempDirectory("triage-mask-");
        try {
            Path app = dir.resolve("app.env"), platform = dir.resolve("platform.env");
            Files.writeString(app, "# comment\nSMTP_PASSWORD=\"correct horse battery\"\nPLAIN_NAME=visible-value\nSHORT_KEY=abc\n");
            Files.writeString(platform, "MK8_SIGNING_KEY = 9f3c5a7e1b2d4c6f8091\nSITE_TOKEN='lower-only-token'\r\n");
            TriagePlugin.envFiles = List.of(app, platform, dir.resolve("missing.env"));

            hidden("a quoted value of the app's .env", "login failed for correct horse battery at 10:00", "correct horse battery");
            hidden("a value of the platform's .env, no format to recognise", "signed with 9f3c5a7e1b2d4c6f8091 ok", "9f3c5a7e1b2d4c6f8091");
            hidden("a single-quoted value with a CRLF line end", "got lower-only-token back", "lower-only-token");
            hidden("a long key kept in no file (set in the system)", "rejected aB3dE5fG7hJ9kL1mN3pQ5rS7 now", "aB3dE5fG7hJ9kL1mN3pQ5rS7");
            kept("a variable whose name is not a secret's", "value visible-value here");
            kept("a value too short to be a secret", "abc is fine");
            kept("a correlation id", "corr=7fcb2c1f-8408-4417-a98c-b04ac0a62f31 done");
            kept("a class, a capability and a path", "WorkflowEngineSupervisorException in tool.calendar.setup at C:/Java/MK8/projects/Kiwi2/system/triage/TriagePlugin.java");

            // Deterministic runbook rules for HTTP 402 (in-flight budget vs exhausted credits)
            var rules = TriagePlugin.runbook(KernelEvent.MAPPER.readTree(Files.readString(Path.of("system/triage/runbook.json"))));
            var inFlight = firstMatch(rules, "OpenAiHttpException: {\"error\":{\"code\":402,\"metadata\":{\"reason\":\"in_flight_budget_exhausted\"}}}");
            check("runbook matches in_flight_budget_exhausted as wait (not troubleshooter)",
                    inFlight != null && "llm-in-flight-budget".equals(inFlight.id()) && "wait".equals(inFlight.action()),
                    inFlight == null ? "null" : inFlight.id() + "/" + inFlight.action());
            var credits = firstMatch(rules, "LLM provider openrouter has no available credits/quota (HTTP 402): add credits");
            check("runbook matches 402 credits exhausted as owner (not troubleshooter)",
                    credits != null && "llm-credits-exhausted".equals(credits.id()) && "owner".equals(credits.action()),
                    credits == null ? "null" : credits.id() + "/" + credits.action());
            var quota = firstMatch(rules, "insufficient_quota: You exceeded your current quota");
            check("runbook matches insufficient_quota as owner",
                    quota != null && "llm-credits-exhausted".equals(quota.id()) && "owner".equals(quota.action()),
                    quota == null ? "null" : quota.id() + "/" + quota.action());
        } finally {
            try (var s = Files.walk(dir)) { for (Path p : s.sorted(Comparator.reverseOrder()).toList()) Files.delete(p); }
        }
        System.out.println(failed == 0 ? "[TRIAGE-MASK] all passed" : "[TRIAGE-MASK] " + failed + " failed");
        if (failed > 0) System.exit(1);
    }

    static TriagePlugin.Rule firstMatch(List<TriagePlugin.Rule> rules, String text) {
        for (var r : rules) if (r.match().matcher(text).find()) return r;
        return null;
    }

    static void hidden(String what, String line, String secret) { check(what, !TriagePlugin.mask(line).contains(secret), TriagePlugin.mask(line)); }
    static void kept(String what, String line) { check(what + " stays readable", TriagePlugin.mask(line).equals(line), TriagePlugin.mask(line)); }
    static void check(String what, boolean ok, String got) {
        System.out.println((ok ? "  PASS  " : "  FAIL  ") + what + (ok ? "" : ": " + got));
        if (!ok) failed++;
    }
}
