// CalendarText — the pure part of the Google Calendar plugin: reading the times people and agents
// write, turning events into short lines, finding free slots and due reminders. No I/O, so the
// tests cover it directly. No JBang header (included via //SOURCES).

import com.fasterxml.jackson.databind.JsonNode;
import java.time.*;
import java.time.format.DateTimeFormatter;
import java.time.format.TextStyle;
import java.util.*;

public final class CalendarText {

    static volatile boolean pt = Locale.getDefault().getLanguage().equals("pt");

    static Locale locale() { return pt ? Locale.forLanguageTag("pt-BR") : Locale.ENGLISH; }

    // ── Reading times ────────────────────────────────────────────────────────

    /** A point written by an agent: a date (all day) or a date-time (zone: given, else the calendar's). */
    record When(LocalDate date, ZonedDateTime time) {
        boolean allDay() { return date != null; }
    }

    /** "2026-12-12" · "2026-12-12T15:00" · "2026-12-12 15:00:30" · "2026-12-12T15:00-03:00" · "…Z". */
    static When parse(String s, ZoneId zone) {
        String v = s == null ? "" : s.strip().replace(' ', 'T');
        if (v.isEmpty()) throw new IllegalArgumentException("a date or date-time is required");
        try {
            if (v.length() == 10) return new When(LocalDate.parse(v), null);
            if (v.endsWith("Z") || v.matches(".*[+-]\\d{2}:\\d{2}$")) return new When(null, OffsetDateTime.parse(v).atZoneSameInstant(zone));
            return new When(null, LocalDateTime.parse(v).atZone(zone));
        } catch (DateTimeException e) {
            throw new IllegalArgumentException("'" + s + "' is not a date (YYYY-MM-DD) or date-time (YYYY-MM-DDTHH:MM)");
        }
    }

    /** The start or end of an event resource: {dateTime} or {date}. */
    static ZonedDateTime at(JsonNode t, ZoneId zone) {
        if (t.hasNonNull("dateTime")) return OffsetDateTime.parse(t.path("dateTime").asText()).atZoneSameInstant(zone);
        return LocalDate.parse(t.path("date").asText()).atStartOfDay(zone);
    }

    static boolean allDay(JsonNode e) { return !e.path("start").hasNonNull("dateTime"); }

    /** {dateTime, timeZone} or {date} for the API. */
    static Map<String, Object> apiTime(When w, ZoneId zone) {
        if (w.allDay()) return Map.of("date", w.date().toString());
        return Map.of("dateTime", w.time().toOffsetDateTime().toString(), "timeZone", zone.getId());
    }

    // ── Recurrence, colors ───────────────────────────────────────────────────

    /** "daily" "weekdays" "weekly" "monthly" "yearly" (optionally ";COUNT=5"…) or a raw "RRULE:…". */
    static List<String> recurrence(String s) {
        if (s == null || s.isBlank()) return null;
        String v = s.strip();
        if (v.toUpperCase(Locale.ROOT).startsWith("RRULE:")) return List.of("RRULE:" + v.substring(6));
        String[] parts = v.split(";", 2);
        String rule = switch (parts[0].toLowerCase(Locale.ROOT)) {
            case "daily" -> "FREQ=DAILY";
            case "weekdays" -> "FREQ=WEEKLY;BYDAY=MO,TU,WE,TH,FR";
            case "weekly" -> "FREQ=WEEKLY";
            case "monthly" -> "FREQ=MONTHLY";
            case "yearly", "annually" -> "FREQ=YEARLY";
            default -> throw new IllegalArgumentException("recurrence must be daily, weekdays, weekly, monthly, yearly or an RRULE (e.g. RRULE:FREQ=WEEKLY;BYDAY=TU,TH;COUNT=10)");
        };
        return List.of("RRULE:" + rule + (parts.length > 1 ? ";" + parts[1].toUpperCase(Locale.ROOT) : ""));
    }

    static final Map<String, String> COLORS = Map.ofEntries(
            Map.entry("lavender", "1"), Map.entry("sage", "2"), Map.entry("grape", "3"), Map.entry("flamingo", "4"),
            Map.entry("banana", "5"), Map.entry("tangerine", "6"), Map.entry("peacock", "7"), Map.entry("graphite", "8"),
            Map.entry("blueberry", "9"), Map.entry("basil", "10"), Map.entry("tomato", "11"),
            Map.entry("purple", "3"), Map.entry("pink", "4"), Map.entry("yellow", "5"), Map.entry("orange", "6"),
            Map.entry("blue", "9"), Map.entry("cyan", "7"), Map.entry("gray", "8"), Map.entry("grey", "8"),
            Map.entry("green", "10"), Map.entry("red", "11"));

    static String colorId(String c) {
        if (c == null || c.isBlank()) return null;
        String v = c.strip().toLowerCase(Locale.ROOT);
        if (v.matches("([1-9]|1[01])")) return v;
        String id = COLORS.get(v);
        if (id == null) throw new IllegalArgumentException("color must be one of " + new TreeSet<>(COLORS.keySet()) + " or 1–11");
        return id;
    }

    // ── Events as text ───────────────────────────────────────────────────────

    static final DateTimeFormatter HM = DateTimeFormatter.ofPattern("HH:mm");

    static String meetOf(JsonNode e) {
        if (e.hasNonNull("hangoutLink")) return e.path("hangoutLink").asText();
        for (JsonNode ep : e.path("conferenceData").path("entryPoints"))
            if ("video".equals(ep.path("entryPointType").asText())) return ep.path("uri").asText();
        return null;
    }

    /** The owner's own answer to an invitation (null when they organize it or are not listed). */
    static String myResponse(JsonNode e) {
        for (JsonNode a : e.path("attendees")) if (a.path("self").asBoolean(false)) return a.path("responseStatus").asText(null);
        return null;
    }

    /** One line: "09:00–10:00 Reunião · 📍 Sala 3 · 🎥" (or "dia todo"), with ❔ for a pending invite. */
    static String line(JsonNode e, ZoneId zone) {
        String when;
        if (allDay(e)) when = pt ? "dia todo" : "all day";
        else when = at(e.path("start"), zone).format(HM) + "–" + at(e.path("end"), zone).format(HM);
        StringBuilder sb = new StringBuilder(when).append("  ").append(e.path("summary").asText(pt ? "(sem título)" : "(no title)"));
        String loc = e.path("location").asText("");
        if (!loc.isBlank()) sb.append(" · 📍 ").append(loc.length() > 60 ? loc.substring(0, 60) + "…" : loc);
        if (meetOf(e) != null) sb.append(" · 🎥");
        String me = myResponse(e);
        if ("needsAction".equals(me)) sb.append(pt ? " · ❔ convite sem resposta" : " · ❔ not answered");
        else if ("tentative".equals(me)) sb.append(pt ? " · talvez" : " · maybe");
        return sb.toString();
    }

    static String day(LocalDate d, LocalDate today) {
        String name = d.getDayOfWeek().getDisplayName(TextStyle.SHORT, locale()) + ", " + d.getDayOfMonth() + " "
                + d.getMonth().getDisplayName(TextStyle.SHORT, locale());
        if (d.equals(today)) return (pt ? "Hoje" : "Today") + " (" + name + ")";
        if (d.equals(today.plusDays(1))) return (pt ? "Amanhã" : "Tomorrow") + " (" + name + ")";
        return Character.toUpperCase(name.charAt(0)) + name.substring(1);
    }

    /** The agenda, one block per day: "**Hoje (sex, 12 dez)**\n• 09:00–10:00 …". */
    static String agenda(List<JsonNode> events, ZoneId zone, LocalDate today) {
        if (events.isEmpty()) return pt ? "Nenhum evento nesse período." : "No events in that period.";
        StringBuilder sb = new StringBuilder();
        LocalDate current = null;
        for (JsonNode e : events) {
            LocalDate d = at(e.path("start"), zone).toLocalDate();
            if (d.isBefore(today) && !allDay(e)) d = today;
            if (!d.equals(current)) {
                if (current != null) sb.append('\n');
                sb.append("**").append(day(d, today)).append("**\n");
                current = d;
            }
            sb.append("• ").append(line(e, zone)).append('\n');
        }
        return sb.toString().strip();
    }

    // ── Free slots ───────────────────────────────────────────────────────────

    record Span(ZonedDateTime start, ZonedDateTime end) {}

    /**
     * Free slots of at least {@code minutes} between from and to, inside working hours (and on
     * weekdays unless {@code weekends}), around the busy spans. At most {@code max}.
     */
    static List<Span> freeSlots(List<Span> busy, ZonedDateTime from, ZonedDateTime to, int minutes,
                                LocalTime workStart, LocalTime workEnd, boolean weekends, int max) {
        List<Span> sorted = new ArrayList<>(busy);
        sorted.sort(Comparator.comparing(Span::start));
        List<Span> out = new ArrayList<>();
        Duration need = Duration.ofMinutes(minutes);
        for (LocalDate d = from.toLocalDate(); !d.isAfter(to.toLocalDate()) && out.size() < max; d = d.plusDays(1)) {
            DayOfWeek w = d.getDayOfWeek();
            if (!weekends && (w == DayOfWeek.SATURDAY || w == DayOfWeek.SUNDAY)) continue;
            ZonedDateTime cursor = max(d.atTime(workStart).atZone(from.getZone()), from);
            ZonedDateTime dayEnd = min(d.atTime(workEnd).atZone(from.getZone()), to);
            cursor = roundUp(cursor);
            for (Span b : sorted) {
                if (!b.end().isAfter(cursor) || !b.start().isBefore(dayEnd)) continue;
                if (Duration.between(cursor, b.start()).compareTo(need) >= 0) {
                    out.add(new Span(cursor, b.start()));
                    if (out.size() >= max) return out;
                }
                cursor = roundUp(max(cursor, b.end()));
            }
            if (Duration.between(cursor, dayEnd).compareTo(need) >= 0) out.add(new Span(cursor, dayEnd));
        }
        return out.size() > max ? out.subList(0, max) : out;
    }

    /** Slots start on a quarter hour. */
    static ZonedDateTime roundUp(ZonedDateTime t) {
        ZonedDateTime z = t.withSecond(0).withNano(0);
        int m = z.getMinute() % 15;
        if (m == 0 && z.equals(t)) return z;
        return z.plusMinutes(15 - m);
    }

    static ZonedDateTime max(ZonedDateTime a, ZonedDateTime b) { return a.isAfter(b) ? a : b; }
    static ZonedDateTime min(ZonedDateTime a, ZonedDateTime b) { return a.isBefore(b) ? a : b; }

    static String slots(List<Span> slots, LocalDate today) {
        if (slots.isEmpty()) return pt ? "Nenhum horário livre com essa duração no período." : "No free slot of that length in the period.";
        StringBuilder sb = new StringBuilder();
        for (Span s : slots)
            sb.append("• ").append(day(s.start().toLocalDate(), today)).append(": ")
              .append(s.start().format(HM)).append("–").append(s.end().format(HM)).append('\n');
        return sb.toString().strip();
    }

    // ── Reminders ────────────────────────────────────────────────────────────

    /** Events that start within {@code minutes} from now (and not more than a minute ago), not yet told. */
    static List<JsonNode> due(List<JsonNode> events, ZonedDateTime now, int minutes, Set<String> told, ZoneId zone) {
        List<JsonNode> out = new ArrayList<>();
        for (JsonNode e : events) {
            if (allDay(e) || "cancelled".equals(e.path("status").asText()) || "declined".equals(myResponse(e))) continue;
            ZonedDateTime start = at(e.path("start"), zone);
            long until = Duration.between(now, start).toSeconds();
            if (until > minutes * 60L || until < -60) continue;
            if (told.contains(key(e))) continue;
            out.add(e);
        }
        return out;
    }

    /** The identity of one occurrence: id plus start (a moved event is announced again). */
    static String key(JsonNode e) {
        return e.path("id").asText() + "@" + e.path("start").path("dateTime").asText(e.path("start").path("date").asText());
    }

    static String reminder(JsonNode e, ZonedDateTime now, ZoneId zone) {
        ZonedDateTime start = at(e.path("start"), zone);
        long min = Math.max(0, Math.round(Duration.between(now, start).toSeconds() / 60.0));
        String head = min == 0 ? (pt ? "Agora" : "Now") : (pt ? "Em " + min + " min" : "In " + min + " min");
        StringBuilder sb = new StringBuilder(head).append(" (").append(start.format(HM)).append("): **")
                .append(e.path("summary").asText(pt ? "(sem título)" : "(no title)")).append("**");
        String meet = meetOf(e);
        if (meet != null) sb.append("\n🎥 ").append(meet);
        String loc = e.path("location").asText("");
        if (!loc.isBlank()) sb.append("\n📍 ").append(loc);
        return sb.toString();
    }
}
