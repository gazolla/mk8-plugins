///usr/bin/env jbang "$0" "$@" ; exit $?
//JAVA 26+
//SOURCES ../tools/tool-calendar/CalendarTool.java
//SOURCES ../tools/tool-pdf/PdfTool.java

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.apache.pdfbox.pdmodel.*;
import org.apache.pdfbox.pdmodel.font.PDType1Font;
import org.apache.pdfbox.pdmodel.font.Standard14Fonts;

import java.io.ByteArrayOutputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.time.LocalDate;
import java.util.*;
import java.util.regex.*;

/**
 * CalendarToolTests — unit and integration tests for tool-calendar (SQLite), including
 * end-to-end extraction of C:\Users\gazol\Downloads\feriados.pdf via PdfTool (with a synthetic
 * PDF fallback in CI when the local Downloads file is absent) and batch import into CalendarTool.
 */
public class CalendarToolTests {

    static int passed = 0, failed = 0;

    static void check(String name, boolean ok, Object got) {
        if (ok) { passed++; System.out.println("  PASS  " + name); }
        else { failed++; System.out.println("  FAIL  " + name + ": " + got); }
    }

    static KernelEvent readSingleFrame(ByteArrayOutputStream out) throws Exception {
        try (var in = new java.io.DataInputStream(new java.io.ByteArrayInputStream(out.toByteArray()))) {
            int len = in.readInt();
            byte[] frame = in.readNBytes(len);
            return KernelEvent.MAPPER.readValue(new String(frame, StandardCharsets.UTF_8), KernelEvent.class);
        }
    }

    static JsonNode callCal(String cap, String inputJson, JsonNode principal) throws Exception {
        ObjectNode payload = KernelEvent.MAPPER.createObjectNode();
        payload.set("input", KernelEvent.MAPPER.readTree(inputJson));
        if (principal != null) payload.set("principal", principal);
        KernelEvent ev = KernelEvent.withCorrelation("capability." + cap, payload.toString(), "test", "c1", "s1");
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        CalendarTool.handle(KernelEvent.MAPPER.writeValueAsString(ev), out);
        KernelEvent resp = readSingleFrame(out);
        ObjectNode wrap = KernelEvent.MAPPER.createObjectNode();
        wrap.put("type", resp.type());
        wrap.set("body", KernelEvent.MAPPER.readTree(resp.payload()));
        return wrap;
    }

    static JsonNode callPdf(String cap, String inputJson) throws Exception {
        ObjectNode payload = KernelEvent.MAPPER.createObjectNode();
        payload.set("input", KernelEvent.MAPPER.readTree(inputJson));
        KernelEvent ev = KernelEvent.withCorrelation("capability." + cap, payload.toString(), "test", "p1", "s1");
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        PdfTool.handle(KernelEvent.MAPPER.writeValueAsString(ev), out);
        KernelEvent resp = readSingleFrame(out);
        ObjectNode wrap = KernelEvent.MAPPER.createObjectNode();
        wrap.put("type", resp.type());
        wrap.set("body", KernelEvent.MAPPER.readTree(resp.payload()));
        return wrap;
    }

    static final Map<String, Integer> PT_MONTHS = Map.ofEntries(
            Map.entry("janeiro", 1), Map.entry("fevereiro", 2), Map.entry("março", 3), Map.entry("marco", 3),
            Map.entry("abril", 4), Map.entry("maio", 5), Map.entry("junho", 6),
            Map.entry("julho", 7), Map.entry("agosto", 8), Map.entry("setembro", 9),
            Map.entry("outubro", 10), Map.entry("novembro", 11), Map.entry("dezembro", 12)
    );

    /** Parses CLDF holiday items ("I - 1º de janeiro: Confraternização Universal (feriado nacional);") into event JSON. */
    static ArrayNode parseCldfHolidays(String text, int year) {
        String joined = text.replace("\r\n", "\n").replace("\r", "\n");
        // Join wrapped lines that do not start a new Roman numeral item or Art./Parágrafo
        StringBuilder flat = new StringBuilder();
        for (String raw : joined.split("\n")) {
            String l = raw.strip();
            if (l.isEmpty() || l.startsWith("Ato da Mesa Diretora 321")) continue;
            if (l.matches("^[IVX]+\\s*-\\s*.*") || l.startsWith("Art.") || l.startsWith("Parágrafo") || l.startsWith("Sala de")) {
                if (!flat.isEmpty()) flat.append("\n");
                flat.append(l);
            } else if (!flat.isEmpty()) {
                flat.append(" ").append(l);
            }
        }
        Pattern item = Pattern.compile("^[IVX]+\\s*-\\s*(\\d{1,2})[º°]?\\s+d[ea]\\s+([\\p{L}]+):\\s*(.+?)[;.]?\\s*(?:e)?$");
        ArrayNode events = KernelEvent.MAPPER.createArrayNode();
        for (String line : flat.toString().split("\n")) {
            Matcher m = item.matcher(line.strip());
            if (!m.matches()) continue;
            int day = Integer.parseInt(m.group(1));
            Integer month = PT_MONTHS.get(m.group(2).toLowerCase(Locale.ROOT));
            if (month == null) continue;
            String desc = m.group(3).strip().replaceAll("[;.]\\s*e?$", "").strip();
            boolean isHoliday = desc.toLowerCase(Locale.ROOT).contains("feriado");
            String category = isHoliday ? "holiday" : "optional_holiday";
            String title = desc.startsWith("(") && desc.endsWith(")") ? desc.substring(1, desc.length() - 1).strip() : desc;
            ObjectNode ev = KernelEvent.MAPPER.createObjectNode();
            ev.put("date", LocalDate.of(year, month, day).toString());
            ev.put("title", title);
            ev.put("category", category);
            ev.put("allDay", true);
            events.add(ev);
        }
        return events;
    }

    static void createSyntheticFeriadosPdf(Path dest) throws Exception {
        String[] lines = {
                "ATO DA MESA DIRETORA N 321, DE 2026 - FERIADOS 2027",
                "I - 1 de janeiro: Confraternizacao Universal (feriado nacional);",
                "II - 5 de janeiro: (ponto facultativo - Posse do Presidente da Republica);",
                "III - 6 de janeiro: (ponto facultativo - Posse da Governadora do DF);",
                "IV - 8 de fevereiro: Carnaval (ponto facultativo);",
                "V - 9 de fevereiro: Carnaval (ponto facultativo);",
                "VI - 10 de fevereiro: quarta-feira de cinzas (ponto facultativo);",
                "VII - 25 de marco: quinta-feira Santa (ponto facultativo);",
                "VIII - 26 de marco: Paixao de Cristo (feriado nacional);",
                "IX - 20 de abril: (ponto facultativo)",
                "X - 21 de abril: Aniversario de Brasilia (feriado local) e Tiradentes (feriado nacional);",
                "XI - 1 de maio: Dia Mundial do Trabalho (feriado nacional);",
                "XII - 27 de maio: Corpus Christi (feriado local);",
                "XIII - 28 de maio: (ponto facultativo);",
                "XIV - 6 de setembro: (ponto facultativo);",
                "XV - 7 de setembro: Independencia do Brasil (feriado nacional);",
                "XVI - 11 de outubro: (ponto facultativo)",
                "XVII - 12 de outubro: Nossa Senhora Aparecida (feriado nacional);",
                "XVIII - 28 de outubro: Dia do Servidor Publico (ponto facultativo);",
                "XIX - 1 de novembro: (ponto facultativo);",
                "XX - 2 de novembro: Finados (feriado nacional);",
                "XXI - 15 de novembro: Proclamacao da Republica (feriado nacional);",
                "XXII - 20 de novembro: Dia Nacional de Zumbi e da Consciencia Negra (feriado nacional);",
                "XXIII - 29 de novembro: (ponto facultativo);",
                "XXIV - 30 de novembro: Dia do Evangelico (feriado local);",
                "XV - 25 de dezembro: Natal (feriado nacional)."
        };
        try (PDDocument doc = new PDDocument()) {
            PDPage page = new PDPage();
            doc.addPage(page);
            try (PDPageContentStream cs = new PDPageContentStream(doc, page)) {
                cs.beginText();
                cs.setFont(new PDType1Font(Standard14Fonts.FontName.HELVETICA), 10);
                cs.setLeading(14f);
                cs.newLineAtOffset(40, 750);
                for (String l : lines) { cs.showText(l); cs.newLine(); }
                cs.endText();
            }
            doc.save(dest.toFile());
        }
    }

    public static void main(String[] args) throws Exception {
        Path tmp = Files.createTempDirectory("mk8-calendar-test-");
        try {
            CalendarTool.dbPathOverride = tmp.resolve("calendar.db");
            CalendarTool.cfg = new PluginConfig(KernelEvent.MAPPER.readTree(
                    "{\"id\":\"tool-calendar\",\"config\":{\"defaultWorkStart\":\"08:00\",\"defaultWorkEnd\":\"18:00\",\"maxBatchSize\":500,\"maxRangeDays\":730}}"));

            // 1. Basic CRUD + persistence
            JsonNode add1 = callCal("local.calendar.add",
                    "{\"title\":\"Dentista\",\"date\":\"2027-03-10\",\"startTime\":\"09:00\",\"endTime\":\"10:00\",\"location\":\"Clinica\"}", null);
            check("add timed event ok", "capability.result".equals(add1.path("type").asText())
                    && add1.path("body").path("result").path("addedCount").asInt() == 1, add1);
            String id1 = add1.path("body").path("result").path("added").get(0).path("id").asText();

            // Overlapping event -> conflict detection
            callCal("local.calendar.add",
                    "{\"title\":\"Reuniao\",\"date\":\"2027-03-10\",\"startTime\":\"09:30\",\"endTime\":\"10:30\"}", null);
            JsonNode listed = callCal("local.calendar.list", "{\"from\":\"2027-03-01\",\"to\":\"2027-03-31\"}", null);
            check("list returns 2 events", listed.path("body").path("result").path("count").asInt() == 2, listed);
            check("list detects timed conflict", listed.path("body").path("result").path("conflicts").size() == 1, listed);

            // Update event
            JsonNode upd = callCal("local.calendar.update",
                    "{\"id\":\"" + id1 + "\",\"startTime\":\"11:00\",\"endTime\":\"12:00\",\"title\":\"Dentista remarcado\"}", null);
            check("update ok", upd.path("body").path("result").path("updated").asBoolean(), upd);
            JsonNode listedAfter = callCal("local.calendar.list", "{\"from\":\"2027-03-01\",\"to\":\"2027-03-31\"}", null);
            check("conflict resolved after update", listedAfter.path("body").path("result").path("conflicts").size() == 0, listedAfter);

            // Delete by id
            JsonNode del = callCal("local.calendar.delete", "{\"id\":\"" + id1 + "\"}", null);
            check("delete by id ok", del.path("body").path("result").path("deletedCount").asInt() == 1, del);

            // 2. Recurrence expansion (weekly & yearly)
            callCal("local.calendar.add",
                    "{\"title\":\"Futebol\",\"date\":\"2027-05-01\",\"startTime\":\"16:00\",\"endTime\":\"17:30\",\"recurrence\":\"weekly\",\"recurrenceUntil\":\"2027-05-22\"}", null);
            JsonNode recList = callCal("local.calendar.list", "{\"from\":\"2027-05-01\",\"to\":\"2027-05-31\",\"query\":\"futebol\"}", null);
            check("weekly recurrence expands 4 dates", recList.path("body").path("result").path("count").asInt() == 4, recList);

            // 3. Free slots
            JsonNode free = callCal("local.calendar.free", "{\"from\":\"2027-05-01\",\"to\":\"2027-05-01\",\"workStart\":\"08:00\",\"workEnd\":\"18:00\"}", null);
            JsonNode slots = free.path("body").path("result").path("days").get(0).path("slots");
            check("free slots splits around 16:00-17:30", slots.size() == 2
                    && "08:00".equals(slots.get(0).path("start").asText())
                    && "16:00".equals(slots.get(0).path("end").asText())
                    && "17:30".equals(slots.get(1).path("start").asText()), slots);

            // 4. Area isolation (family)
            JsonNode dad = KernelEvent.MAPPER.readTree("{\"id\":\"dad\",\"primary\":true,\"home\":\"dad\",\"areas\":[\"dad\",\"familia\"]}");
            JsonNode son = KernelEvent.MAPPER.readTree("{\"id\":\"son\",\"primary\":false,\"home\":\"son\",\"areas\":[\"son\",\"familia\"]}");
            JsonNode stranger = KernelEvent.MAPPER.readTree("{}");

            JsonNode sonAdd = callCal("local.calendar.add", "{\"title\":\"Prova de Matematica\",\"date\":\"2027-06-10\"}", son);
            String sonEventId = sonAdd.path("body").path("result").path("added").get(0).path("id").asText();
            callCal("local.calendar.add", "{\"title\":\"Almoco em Familia\",\"date\":\"2027-06-10\",\"area\":\"familia\"}", dad);

            JsonNode dadSees = callCal("local.calendar.list", "{\"from\":\"2027-06-01\",\"to\":\"2027-06-30\"}", dad);
            check("dad sees familia but not son private", dadSees.path("body").path("result").path("count").asInt() == 1, dadSees);
            JsonNode sonSees = callCal("local.calendar.list", "{\"from\":\"2027-06-01\",\"to\":\"2027-06-30\"}", son);
            check("son sees son + familia", sonSees.path("body").path("result").path("count").asInt() == 2, sonSees);
            JsonNode dadDelSon = callCal("local.calendar.delete", "{\"id\":\"" + sonEventId + "\"}", dad);
            check("dad cannot delete son private event", "capability.error".equals(dadDelSon.path("type").asText()), dadDelSon);
            JsonNode sonWriteDad = callCal("local.calendar.add", "{\"title\":\"x\",\"date\":\"2027-06-11\",\"area\":\"dad\"}", son);
            check("son cannot write in dad area", "capability.error".equals(sonWriteDad.path("type").asText()), sonWriteDad);
            JsonNode strangerTry = callCal("local.calendar.list", "{\"from\":\"2027-06-01\",\"to\":\"2027-06-30\"}", stranger);
            check("stranger principal denied", "capability.error".equals(strangerTry.path("type").asText()), strangerTry);

            // 5. Fail-closed validation
            check("invalid date rejected", "capability.error".equals(callCal("local.calendar.add", "{\"title\":\"x\",\"date\":\"2027-99-99\"}", null).path("type").asText()), "bad date");
            check("endTime <= startTime rejected", "capability.error".equals(callCal("local.calendar.add", "{\"title\":\"x\",\"date\":\"2027-06-01\",\"startTime\":\"14:00\",\"endTime\":\"13:00\"}", null).path("type").asText()), "bad times");
            check("delete without id/source rejected", "capability.error".equals(callCal("local.calendar.delete", "{}", null).path("type").asText()), "empty delete");
            check("list to < from rejected", "capability.error".equals(callCal("local.calendar.list", "{\"from\":\"2027-06-10\",\"to\":\"2027-06-01\"}", null).path("type").asText()), "bad range");

            // 6. ICS import (using workspace temp file)
            Path icsFile = Workspace.ROOT.resolve("test-cal-" + System.nanoTime() + ".ics");
            Files.createDirectories(icsFile.getParent());
            try {
                Files.writeString(icsFile, """
                        BEGIN:VCALENDAR
                        VERSION:2.0
                        BEGIN:VEVENT
                        SUMMARY:Aniversario da Vo
                        DTSTART;VALUE=DATE:20270815
                        CATEGORIES:birthday
                        RRULE:FREQ=YEARLY
                        END:VEVENT
                        END:VCALENDAR
                        """, StandardCharsets.UTF_8);
                JsonNode icsRes = callCal("local.calendar.import_ics", "{\"file\":\"" + icsFile.getFileName() + "\"}", null);
                check("import_ics adds event", "capability.result".equals(icsRes.path("type").asText())
                        && icsRes.path("body").path("result").path("addedCount").asInt() == 1, icsRes);
            } finally {
                Files.deleteIfExists(icsFile);
            }

            // 7. End-to-end: feriados.pdf -> PdfTool.extract -> CalendarTool batch import (25 holidays of 2027)
            Path userDownloadsPdf = Path.of("C:\\Users\\gazol\\Downloads\\feriados.pdf");
            Path wsPdf = Workspace.ROOT.resolve("test-feriados-" + System.nanoTime() + ".pdf");
            boolean usedRealPdf = Files.isRegularFile(userDownloadsPdf);
            try {
                if (usedRealPdf) Files.copy(userDownloadsPdf, wsPdf, StandardCopyOption.REPLACE_EXISTING);
                else createSyntheticFeriadosPdf(wsPdf);

                JsonNode pdfRes = callPdf("tool.pdf.extract", "{\"op\":\"text\",\"file\":\"" + wsPdf.getFileName() + "\"}");
                check("PdfTool extracted text (" + (usedRealPdf ? "real Downloads/feriados.pdf" : "synthetic CI PDF") + ")",
                        "capability.result".equals(pdfRes.path("type").asText()), pdfRes);

                StringBuilder fullText = new StringBuilder();
                for (JsonNode pg : pdfRes.path("body").path("result").path("pages")) {
                    fullText.append(pg.path("text").asText("")).append("\n");
                }
                ArrayNode holidays = parseCldfHolidays(fullText.toString(), 2027);
                check("parsed 25 CLDF 2027 holidays/optional dates", holidays.size() == 25, holidays.size());

                ObjectNode batchReq = KernelEvent.MAPPER.createObjectNode();
                batchReq.put("area", "familia");
                batchReq.put("source", "feriados-2027.pdf");
                batchReq.set("events", holidays);
                JsonNode imp1 = callCal("local.calendar.add", batchReq.toString(), dad);
                check("imported 25 holidays into familia area",
                        imp1.path("body").path("result").path("addedCount").asInt() == 25
                                && imp1.path("body").path("result").path("skippedCount").asInt() == 0, imp1);

                // Re-import must be idempotent (0 added, 25 skipped)
                JsonNode imp2 = callCal("local.calendar.add", batchReq.toString(), dad);
                check("re-import is idempotent (0 added, 25 skipped)",
                        imp2.path("body").path("result").path("addedCount").asInt() == 0
                                && imp2.path("body").path("result").path("skippedCount").asInt() == 25, imp2);

                // Query full year 2027 in familia area (25 holidays + 1 "Almoco em Familia" from section 4)
                JsonNode yearList = callCal("local.calendar.list", "{\"from\":\"2027-01-01\",\"to\":\"2027-12-31\",\"area\":\"familia\"}", son);
                long fromPdf = 0;
                for (JsonNode ev : yearList.path("body").path("result").path("events")) {
                    if ("feriados-2027.pdf".equals(ev.path("source").asText())) fromPdf++;
                }
                check("son sees all 25 familia holidays from feriados-2027.pdf in 2027", fromPdf == 25, fromPdf);

                JsonNode onlyHolidays = callCal("local.calendar.list", "{\"from\":\"2027-01-01\",\"to\":\"2027-12-31\",\"area\":\"familia\",\"category\":\"holiday\"}", dad);
                check("12 national/local holidays in 2027", onlyHolidays.path("body").path("result").path("count").asInt() == 12, onlyHolidays);

                JsonNode onlyOptional = callCal("local.calendar.list", "{\"from\":\"2027-01-01\",\"to\":\"2027-12-31\",\"area\":\"familia\",\"category\":\"optional_holiday\"}", dad);
                check("13 optional holidays (ponto facultativo) in 2027", onlyOptional.path("body").path("result").path("count").asInt() == 13, onlyOptional);

                // Free slots skips 2027-04-21 (Aniversario de Brasilia / Tiradentes)
                JsonNode freeApr = callCal("local.calendar.free", "{\"from\":\"2027-04-20\",\"to\":\"2027-04-22\",\"area\":\"familia\"}", dad);
                JsonNode apr21 = freeApr.path("body").path("result").path("days").get(1);
                check("free() flags 2027-04-21 as holiday with no slots",
                        apr21.path("holiday").asBoolean() && apr21.path("slots").isEmpty(), apr21);
            } finally {
                Files.deleteIfExists(wsPdf);
            }

            System.out.println("\n" + passed + " passed, " + failed + " failed");
            System.exit(failed == 0 ? 0 : 1);
        } finally {
            CalendarTool.dbPathOverride = null;
            try (var walk = Files.walk(tmp)) {
                walk.sorted(Comparator.reverseOrder()).forEach(p -> { try { Files.deleteIfExists(p); } catch (Exception ignored) {} });
            }
        }
    }
}
