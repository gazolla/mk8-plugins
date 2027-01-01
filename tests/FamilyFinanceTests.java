///usr/bin/env jbang "$0" "$@" ; exit $?
//JAVA 26+
//SOURCES ../system/family-finance/FinancePlugin.java

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import java.nio.file.*;
import java.time.*;

/**
 * FamilyFinanceTests — unit & SQLite persistence tests for system/family-finance@1.0.0.
 */
public class FamilyFinanceTests {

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
    static final String PEDRO = "{\"id\":\"pedro\",\"name\":\"Pedro\",\"home\":\"pedro\",\"areas\":[\"pedro\",\"familia\"]}";
    static final String OUTSIDER = "{\"id\":\"joao\",\"name\":\"João\",\"home\":\"joao\",\"areas\":[\"joao\"]}";

    public static void main(String[] args) throws Exception {
        FinancePlugin.dbPath = Files.createTempDirectory("mk8-fin-").resolve("family-finance.db");
        ZonedDateTime t0 = ZonedDateTime.of(2027, 1, 10, 9, 0, 0, 0, ZoneId.of("UTC"));
        FinancePlugin.clock = () -> t0;
        Reach.personList = (sess, u) -> {
            try {
                return KernelEvent.MAPPER.readTree("""
                    {"people":[{"id":"ana","name":"Ana"},{"id":"pedro","name":"Pedro"},{"id":"joao","name":"João"}],
                     "spaces":{"familia":["ana","pedro"]}}""");
            } catch (Exception e) { return null; }
        };

        // Expense + split
        JsonNode e1 = call("capability.finance.expense.add",
                "{\"description\":\"Hotel Gramado\",\"amount\":600,\"category\":\"viagem\",\"area\":\"familia\",\"paidBy\":\"ana\",\"splitWith\":[\"ana\",\"pedro\"]}", ANA);
        check("finance: expense.add with split", e1.path("splitCount").asInt() == 2 && e1.path("amount").asDouble() == 600.0, e1);

        // Split balance: Pedro owes Ana 300
        JsonNode bal = call("capability.finance.split.balance", "{\"area\":\"familia\"}", ANA);
        check("finance: split.balance computes pedro -> ana 300",
                bal.path("settlements").size() == 1
                        && "pedro".equals(bal.path("settlements").get(0).path("from").asText())
                        && "ana".equals(bal.path("settlements").get(0).path("to").asText())
                        && bal.path("settlements").get(0).path("amount").asDouble() == 300.0, bal);

        // Recurring bill + reminder tick + paid with price hike detection
        JsonNode b = call("capability.finance.bill.add",
                "{\"name\":\"Netflix\",\"kind\":\"subscription\",\"dueDay\":15,\"amount\":50,\"to\":\"familia\",\"warnDays\":[5,0]}", ANA);
        String bid = b.path("id").asText();
        check("finance: bill.add computes nextDue 2027-01-15", "2027-01-15".equals(b.path("nextDue").asText()), b);

        var alerts1 = FinancePlugin.tick(null);
        var alerts2 = FinancePlugin.tick(null);
        check("finance: tick sends 5-day bill reminder once",
                alerts1.size() == 1 && alerts2.isEmpty() && "familia".equals(alerts1.get(0).get("to")), alerts1);

        JsonNode paid = call("capability.finance.bill.paid", "{\"id\":\"" + bid + "\",\"amount\":60}", ANA);
        check("finance: bill.paid flags 20% price hike and advances nextDue",
                paid.path("priceHikePercent").asDouble() == 20.0 && "2027-02-15".equals(paid.path("nextDue").asText()), paid);

        // Summary includes expense (600) + paid bill (60) = 660 and subscription = 60
        JsonNode sum = call("capability.finance.summary", "{\"month\":\"2027-01\",\"area\":\"familia\"}", ANA);
        check("finance: summary totals and subscriptions",
                sum.path("total").asDouble() == 660.0 && sum.path("subscriptionsMonthlyTotal").asDouble() == 60.0, sum);

        // Area isolation: outsider cannot read or remove familia records
        check("finance: outsider refused familia summary",
                refused(() -> call("capability.finance.summary", "{\"area\":\"familia\"}", OUTSIDER)), "refused");
        check("finance: outsider cannot remove familia bill",
                refused(() -> call("capability.finance.remove", "{\"id\":\"" + bid + "\"}", OUTSIDER)), "refused");

        // Security: card number (valid Luhn) refused
        check("finance: Luhn card number in notes refused",
                refused(() -> call("capability.finance.expense.add",
                        "{\"description\":\"Compra\",\"amount\":10,\"notes\":\"Cartão 4532-0151-1283-0366\"}", ANA)), "refused");

        // Invalid values refused
        check("finance: negative amount refused",
                refused(() -> call("capability.finance.expense.add", "{\"description\":\"X\",\"amount\":-5}", ANA)), "refused");
        check("finance: dueDay 32 refused",
                refused(() -> call("capability.finance.bill.add", "{\"name\":\"Luz\",\"dueDay\":32}", ANA)), "refused");

        // Remove works for owner
        JsonNode rem = call("capability.finance.remove", "{\"id\":\"" + bid + "\"}", ANA);
        check("finance: remove works", bid.equals(rem.path("removed").asText()), rem);

        System.out.println("\n[FAMILY-FINANCE] " + passed + " passed, " + failed + " failed");
        if (failed > 0) System.exit(1);
    }

    static JsonNode call(String cap, String inputJson, String principalJson) throws Exception {
        ObjectNode p = KernelEvent.MAPPER.createObjectNode();
        p.set("input", KernelEvent.MAPPER.readTree(inputJson));
        if (principalJson != null) p.set("principal", KernelEvent.MAPPER.readTree(principalJson));
        return KernelEvent.MAPPER.valueToTree(FinancePlugin.dispatch(cap, p, "tg-1"));
    }
}
