///usr/bin/env jbang "$0" "$@" ; exit $?
//JAVA 26+
//SOURCES ../system/family-home/HomePlugin.java

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import java.nio.file.*;
import java.time.*;
import java.util.*;

/**
 * FamilyHomeTests — unit tests for system/family-home@1.0.0.
 */
public class FamilyHomeTests {

    static int passed = 0, failed = 0;

    static void check(String name, boolean ok, Object detail) {
        if (ok) { passed++; System.out.println("  PASS  " + name); }
        else { failed++; System.out.println("  FAIL  " + name + ": " + detail); }
    }

    static boolean refused(ThrowingRunnable r) {
        try { r.run(); return false; } catch (Exception e) { return true; }
    }

    interface ThrowingRunnable { void run() throws Exception; }

    static final String ANA = "{\"id\":\"ana\",\"name\":\"Ana\",\"home\":\"ana\",\"areas\":[\"ana\",\"familia\"]}";
    static final String PEDRO = "{\"id\":\"pedro\",\"name\":\"Pedro\",\"home\":\"pedro\",\"areas\":[\"pedro\"]}";

    public static void main(String[] args) throws Exception {
        HomePlugin.file = Files.createTempDirectory("mk8-home-").resolve("family-home.json");
        ZonedDateTime t0 = ZonedDateTime.of(2027, 1, 10, 9, 30, 0, 0, ZoneId.of("UTC"));
        HomePlugin.clock = () -> t0;
        Reach.personList = (sess, u) -> {
            try {
                return KernelEvent.MAPPER.readTree("""
                    {"people":[{"id":"ana","name":"Ana"},{"id":"pedro","name":"Pedro"}],
                     "spaces":{"familia":["ana"]}}""");
            } catch (Exception e) { return null; }
        };

        // Maintenance add + done + advance
        JsonNode m = call("capability.home.maint.add",
                "{\"what\":\"Trocar filtro de água\",\"everyMonths\":6,\"lastDone\":\"2026-07-17\",\"to\":\"familia\",\"warnDays\":[7,0]}", ANA);
        String mid = m.path("id").asText();
        check("home: maint.add computes nextDue", "2027-01-17".equals(m.path("nextDue").asText()) && "familia".equals(m.path("to").asText()), m);

        // Tick sends 7-day reminder once
        var alerts1 = HomePlugin.tick(null);
        var alerts2 = HomePlugin.tick(null);
        check("home: tick sends 7-day maint alert once", alerts1.size() == 1 && alerts2.isEmpty()
                && "familia".equals(alerts1.get(0).get("to")), alerts1);

        // Maintenance done advances nextDue and logs history
        JsonNode done = call("capability.home.maint.done", "{\"id\":\"" + mid + "\",\"date\":\"2027-01-10\",\"cost\":\"R$ 95\"}", ANA);
        check("home: maint.done advances nextDue", "2027-07-10".equals(done.path("nextDue").asText()) && done.path("historyCount").asInt() == 1, done);

        // Warranty add + docPath traversal refused
        JsonNode w = call("capability.home.warranty.add",
                "{\"item\":\"Geladeira Brastemp\",\"boughtOn\":\"2026-01-17\",\"expiresOn\":\"2027-01-17\",\"store\":\"Magalu\",\"docPath\":\"familia:notas/geladeira.pdf\",\"to\":\"familia\"}", ANA);
        check("home: warranty.add works", "2027-01-17".equals(w.path("expiresOn").asText()), w);
        check("home: docPath with .. refused", refused(() -> call("capability.home.warranty.add",
                "{\"item\":\"TV\",\"expiresOn\":\"2028-01-01\",\"docPath\":\"../secret.txt\"}", ANA)), "refused");
        check("home: expiresOn before boughtOn refused", refused(() -> call("capability.home.warranty.add",
                "{\"item\":\"TV\",\"boughtOn\":\"2027-05-01\",\"expiresOn\":\"2027-01-01\"}", ANA)), "refused");

        // House fact set & update
        JsonNode f1 = call("capability.home.fact.set", "{\"key\":\"registro-agua\",\"value\":\"Atrás da lavanderia\",\"category\":\"utilities\",\"to\":\"familia\"}", ANA);
        JsonNode f2 = call("capability.home.fact.set", "{\"key\":\"registro-agua\",\"value\":\"Corredor externo\",\"category\":\"utilities\",\"to\":\"familia\"}", ANA);
        check("home: fact.set updates in place", f1.path("id").asText().equals(f2.path("id").asText()), f2);

        // Area isolation: Pedro (not in familia) sees nothing and cannot remove Ana's items
        JsonNode pedroList = call("capability.home.list", "{}", PEDRO);
        check("home: area isolation hides familia from pedro",
                pedroList.path("maintenance").isEmpty() && pedroList.path("warranties").isEmpty() && pedroList.path("facts").isEmpty(), pedroList);
        check("home: pedro cannot remove familia item", refused(() -> call("capability.home.remove", "{\"id\":\"" + mid + "\"}", PEDRO)), "refused");

        // Query + remove by Ana
        JsonNode found = call("capability.home.list", "{\"kind\":\"fact\",\"query\":\"corredor\"}", ANA);
        check("home: list query matches fact", found.path("facts").size() == 1, found);
        JsonNode rem = call("capability.home.remove", "{\"id\":\"" + mid + "\"}", ANA);
        check("home: remove works for owner", mid.equals(rem.path("removed").asText()), rem);

        // Invalid interval refused
        check("home: missing interval refused", refused(() -> call("capability.home.maint.add", "{\"what\":\"Sem ciclo\"}", ANA)), "refused");

        System.out.println("\n[FAMILY-HOME] " + passed + " passed, " + failed + " failed");
        if (failed > 0) System.exit(1);
    }

    static JsonNode call(String cap, String inputJson, String principalJson) throws Exception {
        ObjectNode p = KernelEvent.MAPPER.createObjectNode();
        p.set("input", KernelEvent.MAPPER.readTree(inputJson));
        if (principalJson != null) p.set("principal", KernelEvent.MAPPER.readTree(principalJson));
        return KernelEvent.MAPPER.valueToTree(HomePlugin.dispatch(cap, p, "tg-1"));
    }
}
