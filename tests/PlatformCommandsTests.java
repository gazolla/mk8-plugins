///usr/bin/env jbang "$0" "$@" ; exit $?
//JAVA 26+
//SOURCES ../system/platform/PlatformPlugin.java
//SOURCES ../helpers/Channel.java
//SOURCES ../helpers/SlashCommands.java

import com.fasterxml.jackson.databind.JsonNode;
import java.io.ByteArrayOutputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.util.*;

/**
 * PlatformCommandsTests — unit tests for SlashCommands (declarative command runner) and
 * PlatformPlugin (allowlist, control file, fail-closed checks). Runs inside an MK8 staging app
 * (scripts/Test.java), with no kernel and no network.
 */
public class PlatformCommandsTests {

    static int passed = 0, failed = 0;

    static void check(String name, boolean ok, Object detail) {
        if (ok) { passed++; System.out.println("  PASS  " + name); }
        else { failed++; System.out.println("  FAIL  " + name + ": " + detail); }
    }

    public static void main(String[] args) throws Exception {
        System.out.println("PlatformCommandsTests");
        testManifestCommands();
        testSlashDispatchAndFormatting();
        testPlatformPluginGuards();
        System.out.println("PlatformCommandsTests: " + passed + " passed, " + failed + " failed");
        System.exit(failed == 0 ? 0 : 1);
    }

    static void testManifestCommands() throws Exception {
        for (String ch : List.of("console", "telegram", "discord")) {
            Path manifest = Path.of("system", ch, "plugin.json");
            JsonNode j = KernelEvent.MAPPER.readTree(manifest.toFile());
            List<SlashCommands.Spec> specs = SlashCommands.parse(j.path("config").path("commands"));
            check(ch + " declares all 15 commands", specs.size() == 15, specs.size());
            Set<String> names = new HashSet<>();
            specs.forEach(s -> names.add(s.name()));
            for (String expected : List.of("/builder", "/restart", "/stop", "/health", "/report", "/version",
                    "/status", "/budget", "/approvals", "/incidents", "/logs", "/dashboard", "/updates", "/routines", "/workflows")) {
                check(ch + " has " + expected, names.contains(expected), names);
            }
        }
    }

    static void testSlashDispatchAndFormatting() throws Exception {
        JsonNode cmds = KernelEvent.MAPPER.readTree(Path.of("system/telegram/plugin.json").toFile())
                .path("config").path("commands");
        List<String> replies = new ArrayList<>();
        ByteArrayOutputStream bus = new ByteArrayOutputStream();
        SlashCommands sc = new SlashCommands("telegram", () -> bus, (c, txt) -> replies.add(txt),
                () -> "http://127.0.0.1:8080", cmds);
        Channel ch = new Channel("telegram", "tg", "7", (c, txt) -> replies.add(txt), () -> bus).withCommands(sc);
        Channel.pt = true;
        Channel.texts = KernelEvent.MAPPER.readTree(java.nio.file.Files.readString(java.nio.file.Path.of("system/telegram/plugin.json"))).path("config").path("texts");

        // Unauthorized user cannot run slash commands
        bus.reset(); replies.clear();
        ch.inbound("999", "999", "/restart", null);
        check("unauthorized user refused on /restart", bus.size() == 0 && replies.size() == 1 && replies.getFirst().contains("999"), replies);

        // /dashboard answers directly without bus invoke
        bus.reset(); replies.clear();
        ch.inbound("7", "7", "/dashboard", null);
        check("/dashboard returns URL without bus invoke", bus.size() == 0 && replies.getFirst().contains("http://127.0.0.1:8080"), replies);

        // /reiniciar force dispatches system.platform.restart {force: true} with sessionId
        bus.reset(); replies.clear();
        ch.inbound("7", "7", "/reiniciar force", null);
        KernelEvent invokeEv = readFramed(bus);
        JsonNode p = KernelEvent.MAPPER.readTree(invokeEv.payload());
        check("/reiniciar force invokes system.platform.restart", "system.platform.restart".equals(p.path("name").asText()), p);
        check("/reiniciar force sets force=true", p.path("input").path("force").asBoolean(false), p);
        check("/reiniciar force preserves sessionId for AccessInterceptor", "tg-7".equals(invokeEv.sessionId()), invokeEv.sessionId());

        // Correlated capability.result formats summary cleanly
        replies.clear();
        KernelEvent resEv = KernelEvent.withCorrelation("capability.result",
                "{\"result\":{\"summary\":\"🔄 Reiniciando o Kiwi…\"}}", "platform", invokeEv.correlationId(), invokeEv.sessionId());
        check("channel handles correlated capability.result", ch.handle(resEv) && replies.getFirst().contains("Reiniciando"), replies);

        // /logs telegram 50 parses source + integer lines
        bus.reset(); replies.clear();
        ch.inbound("7", "7", "/logs telegram 50", null);
        KernelEvent logsEv = readFramed(bus);
        JsonNode lp = KernelEvent.MAPPER.readTree(logsEv.payload()).path("input");
        check("/logs parses source and int lines", "telegram".equals(lp.path("source").asText()) && lp.path("lines").asInt() == 50, lp);

        // /logs without args shows usage, does not invoke bus
        bus.reset(); replies.clear();
        ch.inbound("7", "7", "/logs", null);
        check("/logs without arg shows usage", bus.size() == 0 && replies.getFirst().contains("Uso:"), replies);

        // Missing capability (custom recipe without plugin) degrades gracefully
        bus.reset(); replies.clear();
        ch.inbound("7", "7", "/budget", null);
        KernelEvent budEv = readFramed(bus);
        KernelEvent errEv = KernelEvent.withCorrelation("capability.error",
                "{\"error\":\"no provider for budget.status\"}", "kernel", budEv.correlationId(), budEv.sessionId());
        ch.handle(errEv);
        check("missing plugin degrades gracefully", replies.getFirst().contains("não está instalado nesta receita"), replies);

        // Access refusal formats with lock icon
        bus.reset(); replies.clear();
        ch.inbound("7", "7", "/stop", null);
        KernelEvent stopEv = readFramed(bus);
        KernelEvent deniedEv = KernelEvent.withCorrelation("capability.error",
                "{\"error\":\"access denied: guarded capability\"}", "kernel", stopEv.correlationId(), stopEv.sessionId());
        ch.handle(deniedEv);
        check("guarded refusal shows lock icon", replies.getFirst().startsWith("🔒"), replies);

        // /help includes declarative commands
        replies.clear();
        ch.inbound("7", "7", "/help", null);
        check("/help lists /builder and /reiniciar", replies.getFirst().contains("/builder") && replies.getFirst().contains("/reiniciar"), replies);
    }

    static void testPlatformPluginGuards() throws Exception {
        check("valid app name accepted", "kiwi".equals(PlatformPlugin.validatedAppName(Path.of("projects/kiwi"))), "kiwi");
        boolean rejected = false;
        try { PlatformPlugin.validatedAppName(Path.of("bad name!")); } catch (IllegalStateException e) { rejected = true; }
        check("invalid app name rejected", rejected, rejected);

        // writeControlFile writes valid JSON
        Path tmp = Files.createTempDirectory("mk8-plat-test-");
        try {
            Path ctrl = tmp.resolve("k.sock.ctrl");
            PlatformPlugin.writeControlFile(ctrl, "restart", "abc123", "telegram", "tg-7");
            JsonNode j = KernelEvent.MAPPER.readTree(ctrl.toFile());
            check("writeControlFile writes action/token/source/sessionId",
                    "restart".equals(j.path("action").asText()) && "abc123".equals(j.path("token").asText())
                    && "telegram".equals(j.path("source").asText()) && "tg-7".equals(j.path("sessionId").asText()), j);
        } finally {
            Files.walk(tmp).sorted(Comparator.reverseOrder()).forEach(p -> { try { Files.deleteIfExists(p); } catch (Exception ignored) {} });
        }

        // handleControl fails closed without MK8_CONTROL_TOKEN
        boolean refusedCtrl = false;
        try {
            PlatformPlugin.handleControl("restart", KernelEvent.MAPPER.createObjectNode(), KernelEvent.of("capability.system.platform.restart", "{}", "test"));
        } catch (IllegalStateException e) {
            refusedCtrl = e.getMessage().contains("MK8_CONTROL_TOKEN");
        }
        check("handleControl fails closed without MK8_CONTROL_TOKEN", refusedCtrl, refusedCtrl);

        // handleReport rejects invalid date format
        boolean refusedDate = false;
        try {
            PlatformPlugin.handleReport(KernelEvent.MAPPER.readTree("{\"since\":\"not-a-date\"}"));
        } catch (IllegalArgumentException e) {
            refusedDate = true;
        }
        check("handleReport rejects invalid date", refusedDate, refusedDate);

        // handleVersion returns platformVersion and summary
        Map<String, Object> ver = PlatformPlugin.handleVersion();
        check("handleVersion returns summary", ver.containsKey("platformVersion") && ver.get("summary").toString().startsWith("MK8 "), ver);
    }

    static KernelEvent readFramed(ByteArrayOutputStream bus) throws Exception {
        byte[] raw = bus.toByteArray();
        if (raw.length < 5) throw new IllegalStateException("expected framed event, got " + raw.length + " bytes");
        String json = new String(raw, 4, raw.length - 4, StandardCharsets.UTF_8);
        return KernelEvent.MAPPER.readValue(json, KernelEvent.class);
    }
}
