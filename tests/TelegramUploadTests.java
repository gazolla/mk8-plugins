///usr/bin/env jbang "$0" "$@" ; exit $?
//JAVA 26+
//SOURCES ../system/telegram/TelegramPlugin.java

import com.fasterxml.jackson.databind.JsonNode;
import java.io.ByteArrayOutputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.util.*;

/**
 * TelegramUploadTests — unit tests for Channel.document, Channel.uploadRoot, Option B image
 * document handling, filename sanitization, and TelegramPlugin document validation (fail-closed).
 * Runs inside an MK8 staging app (scripts/Test.java), with no kernel and no network.
 */
public class TelegramUploadTests {

    static int passed = 0, failed = 0;

    static void check(String name, boolean ok, Object got) {
        if (ok) { passed++; System.out.println("  PASS  " + name); }
        else { failed++; System.out.println("  FAIL  " + name + ": " + got); }
    }

    static List<KernelEvent> parseEvents(ByteArrayOutputStream bus) throws Exception {
        List<KernelEvent> out = new ArrayList<>();
        byte[] raw = bus.toByteArray();
        try (var in = new java.io.DataInputStream(new java.io.ByteArrayInputStream(raw))) {
            while (in.available() >= 4) {
                int len = in.readInt();
                byte[] frame = in.readNBytes(len);
                out.add(KernelEvent.MAPPER.readValue(new String(frame, StandardCharsets.UTF_8), KernelEvent.class));
            }
        }
        return out;
    }

    public static void main(String[] args) throws Exception {
        Path tmp = Files.createTempDirectory("mk8-tg-upload-");
        try {
            Path ws = tmp.resolve("workspace");
            Path areas = tmp.resolve("areas");
            Files.createDirectories(ws);
            Files.createDirectories(areas);

            // 1. safeFileName & isImageFile
            check("safeFileName strips traversal", Channel.safeFileName("../../etc/passwd").equals("passwd"),
                    Channel.safeFileName("../../etc/passwd"));
            check("safeFileName strips leading dots", Channel.safeFileName("...secret.txt").equals("secret.txt"),
                    Channel.safeFileName("...secret.txt"));
            check("safeFileName replaces spaces", Channel.safeFileName("feriados 2027.pdf").equals("feriados_2027.pdf"),
                    Channel.safeFileName("feriados 2027.pdf"));
            check("safeFileName empty fallback", Channel.safeFileName("...").equals("file"),
                    Channel.safeFileName("..."));
            check("isImageFile by mime", Channel.isImageFile(Path.of("a.bin"), "image/png"), "image/png");
            check("isImageFile by ext", Channel.isImageFile(Path.of("foto.JPG"), null), "foto.JPG");
            check("isImageFile false for pdf", !Channel.isImageFile(Path.of("a.pdf"), "application/pdf"), "pdf");

            // 2. uploadRoot isolation (no policy, primary, non-primary member, traversal)
            List<String> shown = new ArrayList<>();
            ByteArrayOutputStream bus = new ByteArrayOutputStream();
            Channel ch = new Channel("telegram", "tg", "100", (c, t) -> shown.add(t), () -> bus);
            check("uploadRoot no policy -> workspace", ch.uploadRoot("100", ws, areas).equals(ws),
                    ch.uploadRoot("100", ws, areas));

            ch.policy(KernelEvent.MAPPER.readTree("""
                    {"principals":[
                      {"id":"dono","name":"Dono","notices":true,"primary":true,"home":"dono","accounts":["telegram:100"],"sessions":["tg-100"],"areas":["dono","familia"]},
                      {"id":"filho","name":"Filho","notices":false,"primary":false,"home":"filho","accounts":["telegram:200"],"sessions":["tg-200"],"areas":["filho","familia"]},
                      {"id":"bad","name":"Bad","notices":false,"primary":false,"home":"../escape","accounts":["telegram:300"],"sessions":["tg-300"],"areas":["bad"]}
                    ]}"""));
            check("uploadRoot primary -> workspace", ch.uploadRoot("100", ws, areas).equals(ws),
                    ch.uploadRoot("100", ws, areas));
            check("uploadRoot member -> areas/<home>", ch.uploadRoot("200", ws, areas).equals(areas.resolve("filho")),
                    ch.uploadRoot("200", ws, areas));
            boolean traversalBlocked = false;
            try { ch.uploadRoot("300", ws, areas); } catch (SecurityException expected) { traversalBlocked = true; }
            check("uploadRoot blocks traversal home", traversalBlocked, traversalBlocked);

            // 3. Document upload (PDF with caption) for member lands in areas/filho and emits relative path
            Channel.pt = true;
            Path memberRoot = ch.uploadRoot("200", ws, areas);
            Path memberPdf = memberRoot.resolve("telegram/2026-12-31/200-1-feriados.pdf");
            Files.createDirectories(memberPdf.getParent());
            Files.writeString(memberPdf, "dummy pdf");
            bus.reset();
            ch.document("200", "200", "adicione os feriados", "application/pdf", memberRoot, () -> memberPdf);
            List<KernelEvent> evs = parseEvents(bus);
            String promptText = evs.isEmpty() ? "" : KernelEvent.MAPPER.readTree(evs.getLast().payload()).path("text").asText("");
            check("member pdf emits chat.prompt", evs.size() == 1 && "chat.prompt".equals(evs.get(0).type()), evs.size());
            check("member pdf has relative path", promptText.contains("telegram/2026-12-31/200-1-feriados.pdf"), promptText);
            check("member pdf preserves caption", promptText.contains("adicione os feriados"), promptText);
            check("member pdf kept on disk", Files.exists(memberPdf), Files.exists(memberPdf));

            // 4. Option B: image sent as document is preserved on disk AND auto-described
            ch.describeWith((file, q) -> "Comprovante de pagamento de R$ 150,00");
            Path imgFile = ws.resolve("telegram/2026-12-31/100-2-recibo.png");
            Files.createDirectories(imgFile.getParent());
            Files.writeString(imgFile, "png-bytes");
            bus.reset();
            ch.document("100", "100", "guarda esse recibo", "image/png", ws, () -> imgFile);
            evs = parseEvents(bus);
            String imgPrompt = evs.isEmpty() ? "" : KernelEvent.MAPPER.readTree(evs.getLast().payload()).path("text").asText("");
            check("Option B: image kept on disk", Files.exists(imgFile), Files.exists(imgFile));
            check("Option B: prompt has relative path", imgPrompt.contains("telegram/2026-12-31/100-2-recibo.png"), imgPrompt);
            check("Option B: prompt has auto description", imgPrompt.contains("Comprovante de pagamento"), imgPrompt);
            check("Option B: prompt has caption", imgPrompt.contains("guarda esse recibo"), imgPrompt);

            // 5. Option B graceful degradation when describer fails
            ch.describeWith((file, q) -> { throw new RuntimeException("vision offline"); });
            bus.reset();
            ch.document("100", "100", "", "image/png", ws, () -> imgFile);
            evs = parseEvents(bus);
            String degradedPrompt = evs.isEmpty() ? "" : KernelEvent.MAPPER.readTree(evs.getLast().payload()).path("text").asText("");
            check("Option B degraded: still sends path", degradedPrompt.contains("telegram/2026-12-31/100-2-recibo.png"), degradedPrompt);
            check("Option B degraded: file still on disk", Files.exists(imgFile), Files.exists(imgFile));

            // 6. Fail-closed refusals in Channel.document
            // 6a. Unauthorized user
            bus.reset();
            shown.clear();
            ch.document("999", "999", "", "text/plain", ws, () -> imgFile);
            check("unauthorized user blocked", parseEvents(bus).isEmpty(), bus.toString());

            // 6b. Pending secret capture
            ch.session("100");
            ch.handle(KernelEvent.withSession("secret.elicit", "{\"key\":\"K\",\"sessionId\":\"tg-100\"}", "test", "tg-100"));
            bus.reset();
            shown.clear();
            ch.document("100", "100", "", "text/plain", ws, () -> imgFile);
            check("document blocked during secret capture", parseEvents(bus).isEmpty() && !shown.isEmpty(), shown);
            ch.inbound("100", "100", "/cancel", null);

            // 6c. File saved outside allowed root
            Path outside = tmp.resolve("outside.txt");
            Files.writeString(outside, "nope");
            bus.reset();
            shown.clear();
            ch.document("100", "100", "", "text/plain", ws, () -> outside);
            check("file outside root blocked: the assistant hears of it, never of the file", parseEvents(bus).size() == 1
                    && parseEvents(bus).toString().contains("outside the folder") && !parseEvents(bus).toString().contains("outside.txt"), parseEvents(bus));

            // 7. TelegramPlugin.validateDocument & configure (fail-closed)
            TelegramPlugin.configure(KernelEvent.MAPPER.readTree("{\"maxDownloadMb\":5}"));
            check("configure maxDownloadMb=5", TelegramPlugin.maxDownloadBytes == 5L * 1024 * 1024, TelegramPlugin.maxDownloadBytes);

            boolean badCfg = false;
            try { TelegramPlugin.configure(KernelEvent.MAPPER.readTree("{\"maxDownloadMb\":0}")); }
            catch (IllegalArgumentException expected) { badCfg = true; }
            check("configure rejects maxDownloadMb <= 0", badCfg, badCfg);

            for (String blocked : List.of(".env", ".env.prod", "secret.key", "cert.pem", "app.db", "run.exe", "script.ps1")) {
                boolean refused = false;
                try { TelegramPlugin.validateDocument(blocked, 100L); }
                catch (SecurityException expected) { refused = true; }
                check("validateDocument blocks " + blocked, refused, blocked);
            }
            boolean tooBig = false;
            try { TelegramPlugin.validateDocument("big.pdf", 6L * 1024 * 1024); }
            catch (IllegalStateException expected) { tooBig = true; }
            check("validateDocument blocks oversize file", tooBig, tooBig);

            boolean allowedOk = true;
            try {
                TelegramPlugin.validateDocument("feriados.pdf", 50_000L);
                TelegramPlugin.validateDocument("notas.md", 1_000L);
                TelegramPlugin.validateDocument("foto.jpeg", 2_000_000L);
            } catch (Exception e) { allowedOk = false; }
            check("validateDocument allows pdf/md/jpeg within limit", allowedOk, allowedOk);

            System.out.println("\n" + passed + " passed, " + failed + " failed");
            System.exit(failed == 0 ? 0 : 1);
        } finally {
            try (var walk = Files.walk(tmp)) {
                walk.sorted(Comparator.reverseOrder()).forEach(p -> { try { Files.deleteIfExists(p); } catch (Exception ignored) {} });
            }
        }
    }
}
