///usr/bin/env jbang "$0" "$@" ; exit $?
//JAVA 26+
//SOURCES ../tools/tool-lists/ListsTool.java
//SOURCES ../system/family/FamilyPlugin.java
//SOURCES ../system/gmail-watch/GmailWatchPlugin.java

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import java.io.ByteArrayOutputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.time.*;
import java.util.*;

/**
 * FamilyExpansionPhaseBTests — unit & contract tests for Phase B evolutions:
 *   1. tool-lists@1.1.0: section/aisle grouping, cross-section dedup, grouped show, find section
 *   2. family@1.1.0: guest role with automatic fail-safe expiration, child tutorMode guidance
 *   3. gmail-watch@1.2.0: per-principal watchers via access.policy, isolated config/mute/notify, persistence
 */
public class FamilyExpansionPhaseBTests {

    static int passed = 0, failed = 0;

    static void check(String name, boolean ok, Object detail) {
        if (ok) { passed++; System.out.println("  PASS  " + name); }
        else { failed++; System.out.println("  FAIL  " + name + ": " + detail); }
    }

    static boolean refused(ThrowingRunnable r) {
        try { r.run(); return false; } catch (Exception e) { return true; }
    }

    interface ThrowingRunnable { void run() throws Exception; }

    public static void main(String[] args) throws Exception {
        testListsSections();
        testFamilyGuestAndTutor();
        testGmailWatchMultiUser();
        System.out.println("\n[PHASE-B] " + passed + " passed, " + failed + " failed");
        if (failed > 0) System.exit(1);
    }

    // ── 1. tool-lists@1.1.0 ───────────────────────────────────────────────────

    static void testListsSections() throws Exception {
        Path root = Files.createTempDirectory("mk8-lists-b-");
        ListsTool.WORKSPACE = Files.createDirectories(root.resolve("workspace"));
        ListsTool.AREAS = root.resolve("areas");
        ListsTool.today = () -> LocalDate.of(2027, 1, 1);

        JsonNode r1 = runLists("lists.add", "{\"list\":\"compras\",\"items\":[\"Banana\",\"Maçã\"],\"section\":\"Hortifruti\"}");
        check("lists: add with section", r1.path("added").size() == 2 && "Hortifruti".equals(r1.path("section").asText()), r1);

        JsonNode r2 = runLists("lists.add", "{\"list\":\"compras\",\"items\":[\"Leite\",\"Queijo\"],\"section\":\"Laticínios\"}");
        check("lists: add second section", r2.path("added").size() == 2 && r2.path("open").asInt() == 4, r2);

        JsonNode dup = runLists("lists.add", "{\"list\":\"compras\",\"items\":[\"banana\"],\"section\":\"Laticínios\"}");
        check("lists: dedup across sections", dup.path("added").isEmpty() && dup.path("alreadyThere").size() == 1, dup);

        runLists("lists.add", "{\"list\":\"compras\",\"items\":[\"Pilha\"]}");
        JsonNode grouped = runLists("lists.show", "{\"list\":\"compras\",\"grouped\":true}");
        check("lists: show grouped bySection",
                grouped.path("bySection").path("Hortifruti").size() == 2
                        && grouped.path("bySection").path("Laticínios").size() == 2
                        && grouped.path("bySection").path("geral").size() == 1, grouped);

        JsonNode found = runLists("lists.find", "{\"query\":\"maca\"}");
        check("lists: find returns section", found.path("found").size() == 1
                && "Hortifruti".equals(found.path("found").get(0).path("section").asText()), found);

        String longSec = "x".repeat(65);
        check("lists: section > 60 chars refused",
                refused(() -> runLists("lists.add", "{\"list\":\"compras\",\"items\":[\"a\"],\"section\":\"" + longSec + "\"}")), "refused");
    }

    static JsonNode runLists(String cap, String inputJson) throws Exception {
        JsonNode p = KernelEvent.MAPPER.readTree("{\"input\":" + inputJson + "}");
        return KernelEvent.MAPPER.valueToTree(ListsTool.run(cap, p));
    }

    // ── 2. family@1.1.0 ───────────────────────────────────────────────────────

    static void testFamilyGuestAndTutor() throws Exception {
        Path dir = Files.createTempDirectory("mk8-fam-b-");
        Path reg = dir.resolve("users.json");
        Instant t0 = Instant.parse("2027-01-01T12:00:00Z");
        FamilyPlugin.clock = () -> t0;
        Household.clock = () -> FamilyPlugin.clock.get();
        FamilyPlugin.configure(KernelEvent.MAPPER.readTree(Files.readString(Path.of("system/family/plugin.json"))).path("config"));
        Household.announce(reg, KernelEvent.MAPPER.readTree("{\"channel\":\"telegram\",\"prefix\":\"tg\",\"accounts\":[\"100\"]}"));

        // Guest add with valid expiresHours
        var added = Household.add(reg, KernelEvent.MAPPER.readTree(
                "{\"name\":\"Maria\",\"channel\":\"telegram:200\",\"role\":\"guest\",\"relation\":\"babá\",\"expiresHours\":24}"));
        check("family: guest added with expiresAt and alias relation",
                "guest".equals(added.get("role")) && "babysitter".equals(added.get("relation")) && added.get("expiresAt") != null, added);

        // Active guest in policy
        var pol1 = KernelEvent.MAPPER.valueToTree(Household.policy(Household.read(reg), t0.plus(Duration.ofHours(1))));
        JsonNode maria1 = findPrincipal(pol1, "maria");
        check("family: active guest in policy, not guarded, deny external",
                maria1 != null && !maria1.path("guarded").asBoolean(true)
                        && maria1.path("deny").toString().contains("external"), pol1);

        // Expired guest automatically omitted from principals and placed in revokedSessions
        var pol2 = KernelEvent.MAPPER.valueToTree(Household.policy(Household.read(reg), t0.plus(Duration.ofHours(25))));
        check("family: expired guest removed from principals and revoked",
                findPrincipal(pol2, "maria") == null && pol2.path("revokedSessions").toString().contains("tg-200"), pol2);

        // Invalid expiresHours refused
        check("family: guest expiresHours <= 0 refused", refused(() -> Household.add(reg, KernelEvent.MAPPER.readTree(
                "{\"name\":\"Bad\",\"channel\":\"telegram:201\",\"role\":\"guest\",\"expiresHours\":0}"))), "refused");
        check("family: guest expiresHours > max refused", refused(() -> Household.add(reg, KernelEvent.MAPPER.readTree(
                "{\"name\":\"Bad2\",\"channel\":\"telegram:202\",\"role\":\"guest\",\"expiresHours\":9999}"))), "refused");

        // Invite + join as guest
        var inv = Household.invite(reg, KernelEvent.MAPPER.readTree("{\"name\":\"Vó\",\"role\":\"guest\",\"expiresHours\":48}"), t0, "tg-100");
        var joined = Household.join(reg, "telegram", KernelEvent.MAPPER.readTree("{\"account\":\"300\",\"code\":\"" + inv.get("code") + "\"}"), t0.plusSeconds(60));
        check("family: guest invite + join works", joined != null && "vo".equals(joined.get("joined")), joined);

        // Child tutorMode
        Household.add(reg, KernelEvent.MAPPER.readTree("{\"name\":\"Bia\",\"channel\":\"telegram:400\",\"role\":\"child\"}"));
        var upd = Household.update(reg, KernelEvent.MAPPER.readTree("{\"id\":\"bia\",\"born\":\"2018-05-10\",\"tutorMode\":true}"));
        check("family: child tutorMode enabled", Boolean.TRUE.equals(upd.get("tutorMode")), upd);
        var pol3 = KernelEvent.MAPPER.valueToTree(Household.policy(Household.read(reg), t0));
        JsonNode bia = findPrincipal(pol3, "bia");
        check("family: child guidance includes tutor guidance",
                bia != null && bia.path("guidance").asText().contains("Socratic tutor"), bia);

        // tutorMode refused on non-child; expiresHours refused on non-guest
        check("family: tutorMode refused on admin", refused(() -> Household.update(reg,
                KernelEvent.MAPPER.readTree("{\"id\":\"dono\",\"tutorMode\":true}"))), "refused");
        check("family: expiresHours refused on child", refused(() -> Household.update(reg,
                KernelEvent.MAPPER.readTree("{\"id\":\"bia\",\"expiresHours\":10}"))), "refused");
    }

    static JsonNode findPrincipal(JsonNode policy, String id) {
        for (JsonNode p : policy.path("principals")) if (id.equals(p.path("id").asText())) return p;
        return null;
    }

    // ── 3. gmail-watch@1.2.0 ──────────────────────────────────────────────────

    static void testGmailWatchMultiUser() throws Exception {
        GmailWatchPlugin.statePath = Files.createTempDirectory("mk8-gw-b-").resolve("gmail-watch.json");
        GmailWatchPlugin.baseConfig = KernelEvent.MAPPER.readTree(
                "{\"notifyQuery\":\"category:primary\",\"peopleOnly\":true,\"quietHours\":\"23:00-07:00\",\"enabled\":true,\"maxWatchers\":5}");
        GmailWatchPlugin.clock = () -> LocalDateTime.of(2027, 1, 1, 14, 0);
        GmailWatchPlugin.watchers.clear();
        GmailWatchPlugin.primaryId = null;

        List<String> targets = new ArrayList<>();
        GmailWatchPlugin.targetNotifier = (to, txt) -> targets.add(to + ":" + txt);

        JsonNode policy = KernelEvent.MAPPER.readTree("""
            {"version":1,"principals":[
              {"id":"dono","primary":true,"sessions":["tg-100"]},
              {"id":"ana","primary":false,"sessions":["tg-200"]}
            ]}""");
        GmailWatchPlugin.applyPolicy(policy);
        check("gmail-watch: policy registers watcher for ana only",
                "dono".equals(GmailWatchPlugin.primaryId) && GmailWatchPlugin.watchers.containsKey("ana")
                        && !GmailWatchPlugin.watchers.containsKey("dono"), GmailWatchPlugin.watchers.keySet());

        // Per-principal config via handle()
        JsonNode cfgRes = callGw("capability.system.gmail.watch.config",
                "{\"notifyQuery\":\"from:escola.org\",\"peopleOnly\":false}",
                "{\"id\":\"ana\",\"primary\":false}", "tg-200");
        check("gmail-watch: ana config isolated",
                "from:escola.org".equals(cfgRes.path("notifyQuery").asText())
                        && !cfgRes.path("peopleOnly").asBoolean(true)
                        && "category:primary".equals(GmailWatchPlugin.settings().notifyQuery()), cfgRes);

        // Offer message to ana -> notifies "ana"
        var wAna = GmailWatchPlugin.watchers.get("ana");
        int sent = wAna.offer(List.of(new GmailWatchPlugin.Candidate("m1", "Escola <sec@escola.org>", "Reunião", "Sexta 18h", true, false)));
        check("gmail-watch: ana offer notifies to=ana", sent == 1 && targets.size() == 1 && targets.get(0).startsWith("ana:"), targets);

        // Persistence round-trip
        GmailWatchPlugin.watchers.clear();
        GmailWatchPlugin.load();
        check("gmail-watch: reload restores ana overrides",
                GmailWatchPlugin.watchers.containsKey("ana")
                        && "from:escola.org".equals(GmailWatchPlugin.watchers.get("ana").settings().notifyQuery()),
                GmailWatchPlugin.watchers.keySet());

        // Removing ana from policy stops and removes watcher
        GmailWatchPlugin.applyPolicy(KernelEvent.MAPPER.readTree("{\"version\":1,\"principals\":[{\"id\":\"dono\",\"primary\":true,\"sessions\":[\"tg-100\"]}]}"));
        check("gmail-watch: removed principal watcher cleaned up", !GmailWatchPlugin.watchers.containsKey("ana"), GmailWatchPlugin.watchers.keySet());

        // Fail-safe maxWatchers <= 0
        GmailWatchPlugin.baseConfig = KernelEvent.MAPPER.readTree("{\"maxWatchers\":0}");
        check("gmail-watch: maxWatchers <= 0 refused", refused(GmailWatchPlugin::maxWatchers), "refused");
    }

    static JsonNode callGw(String type, String inputJson, String principalJson, String session) throws Exception {
        ObjectNode payload = KernelEvent.MAPPER.createObjectNode();
        payload.set("input", KernelEvent.MAPPER.readTree(inputJson));
        if (principalJson != null) payload.set("principal", KernelEvent.MAPPER.readTree(principalJson));
        KernelEvent ev = KernelEvent.withCorrelation(type, payload.toString(), "test", "c1", session);
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        GmailWatchPlugin.handle(KernelEvent.MAPPER.writeValueAsString(ev), out);
        try (var in = new java.io.DataInputStream(new java.io.ByteArrayInputStream(out.toByteArray()))) {
            int len = in.readInt();
            KernelEvent rep = KernelEvent.MAPPER.readValue(new String(in.readNBytes(len), StandardCharsets.UTF_8), KernelEvent.class);
            return KernelEvent.MAPPER.readTree(rep.payload()).path("result");
        }
    }
}
