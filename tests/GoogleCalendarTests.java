///usr/bin/env jbang "$0" "$@" ; exit $?
//JAVA 21+
//SOURCES ../system/google-calendar/CalendarPlugin.java

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.sun.net.httpserver.HttpServer;
import java.io.ByteArrayOutputStream;
import java.net.InetSocketAddress;
import java.net.URI;
import java.net.URLDecoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.time.*;
import java.util.*;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;

/**
 * GoogleCalendarTests — the Google Calendar plugin (system/google-calendar, optional: in no recipe) against a
 * fake Google: one local HTTP server plays the OAuth token endpoint (checking PKCE) and the Calendar
 * API v3 (calendars, events, quick add, patch, move, delete, freeBusy) in memory. The loopback
 * sign-in runs for real: the test "browser" follows the redirect to the plugin's listener.
 * Runs inside an MK8 staging app: jbang scripts/Test.java --mk8 ../MK8 --plugin google-calendar
 */
public class GoogleCalendarTests {

    static int passed = 0, failed = 0;
    static final ZoneId SP = ZoneId.of("America/Sao_Paulo");

    public static void main(String[] args) throws Exception {
        test("text: times, recurrence, colors, event lines and the agenda",   GoogleCalendarTests::text);
        test("free slots: busy blocks, working hours, weekends, quarters",    GoogleCalendarTests::slots);
        test("reminders: the window, once, never declined or all-day",        GoogleCalendarTests::reminders);
        test("onboarding: client guide, secret guide, then a sign-in link",   GoogleCalendarTests::onboardingSteps);
        test("sign-in: PKCE, the loopback redirect, token to the vault",      GoogleCalendarTests::signIn);
        test("sign-in from a phone: the pasted address; wrong state refused", GoogleCalendarTests::pastedAddress);
        test("agenda: shown calendars merged in order, text by day, search",  GoogleCalendarTests::agenda);
        test("create: Meet, guests invited, reminders, recurrence, conflict",  GoogleCalendarTests::create);
        test("update: moving keeps the length, guests, move to a calendar",   GoogleCalendarTests::update);
        test("respond, delete one and the series, quick add",                 GoogleCalendarTests::respondDelete);
        test("free time with a guest's calendar (freeBusy)",                  GoogleCalendarTests::freeTime);
        test("manifest: what changes the calendar is external (refused to a child)", GoogleCalendarTests::externalTags);
        test("reminder and morning agenda reach the owner once",              GoogleCalendarTests::tick);
        test("the agenda's window: three hours from its time, up to midnight", GoogleCalendarTests::briefingWindow);
        test("a revoked authorization says how to fix it; disconnect",        GoogleCalendarTests::revoked);
        test("per person: her own token, her own sign-in link (F5)",          GoogleCalendarTests::perPerson);
        System.out.println("\n" + passed + " passed, " + failed + " failed");
        System.exit(failed == 0 ? 0 : 1);
    }

    // ── Pure parts ───────────────────────────────────────────────────────────

    static void text() throws Exception {
        CalendarText.pt = true;
        var w = CalendarText.parse("2026-12-12T15:00", SP);
        check(w.time().toOffsetDateTime().toString().equals("2026-12-12T15:00-03:00"), "local time: " + w);
        check(CalendarText.parse("2026-12-12", SP).allDay(), "a date is all day");
        check(CalendarText.parse("2026-12-12T18:00Z", SP).time().getHour() == 15, "UTC converted");
        check(CalendarText.parse("2026-12-12 09:30", SP).time().getMinute() == 30, "space accepted");
        expectError(() -> CalendarText.parse("amanhã", SP), "is not a date");
        check(CalendarText.recurrence("weekdays").equals(List.of("RRULE:FREQ=WEEKLY;BYDAY=MO,TU,WE,TH,FR")), "weekdays");
        check(CalendarText.recurrence("weekly;count=4").equals(List.of("RRULE:FREQ=WEEKLY;COUNT=4")), "count");
        check(CalendarText.recurrence("RRULE:FREQ=DAILY;INTERVAL=2").get(0).equals("RRULE:FREQ=DAILY;INTERVAL=2"), "raw rule");
        expectError(() -> CalendarText.recurrence("sometimes"), "recurrence must be");
        check(CalendarText.colorId("tomato").equals("11") && CalendarText.colorId("Red").equals("11") && CalendarText.colorId("7").equals("7"), "colors");
        JsonNode e = json("{\"id\":\"e1\",\"summary\":\"Daily\",\"location\":\"Sala 3\",\"hangoutLink\":\"https://meet.google.com/abc\","
                + "\"start\":{\"dateTime\":\"2026-12-12T09:00:00-03:00\"},\"end\":{\"dateTime\":\"2026-12-12T09:30:00-03:00\"},"
                + "\"attendees\":[{\"email\":\"eu@x.com\",\"self\":true,\"responseStatus\":\"needsAction\"}]}");
        String line = CalendarText.line(e, SP);
        check(line.equals("09:00–09:30  Daily · 📍 Sala 3 · 🎥 · ❔ convite sem resposta"), line);
        JsonNode allDay = json("{\"summary\":\"Feriado\",\"start\":{\"date\":\"2026-12-13\"},\"end\":{\"date\":\"2026-12-14\"}}");
        String ag = CalendarText.agenda(List.of(e, allDay), SP, LocalDate.of(2026, 12, 12));
        check(ag.startsWith("**Hoje (sáb., 12 dez") || ag.startsWith("**Hoje (sáb, 12 dez"), ag);
        check(ag.contains("**Amanhã (") && ag.contains("• dia todo  Feriado"), ag);
    }

    static void slots() {
        ZonedDateTime from = ZonedDateTime.of(2026, 12, 11, 8, 0, 0, 0, SP);           // a Friday
        ZonedDateTime to = from.plusDays(4);
        var busy = List.of(span(from.withHour(9), from.withHour(10).withMinute(20)), span(from.withHour(11), from.withHour(17)));
        var s = CalendarText.freeSlots(busy, from, to, 30, LocalTime.of(9, 0), LocalTime.of(18, 0), false, 10);
        check(s.get(0).start().getHour() == 10 && s.get(0).start().getMinute() == 30 && s.get(0).end().getHour() == 11, "after the first block, on a quarter: " + s.get(0));
        check(s.get(1).start().getHour() == 17 && s.get(1).end().getHour() == 18, "end of day: " + s.get(1));
        check(s.get(2).start().getDayOfWeek() == DayOfWeek.MONDAY && s.get(2).start().getHour() == 9, "weekend skipped: " + s.get(2));
        var withWeekend = CalendarText.freeSlots(busy, from, to, 30, LocalTime.of(9, 0), LocalTime.of(18, 0), true, 10);
        check(withWeekend.get(2).start().getDayOfWeek() == DayOfWeek.SATURDAY, "weekends when asked");
        check(CalendarText.freeSlots(busy, from, to, 120, LocalTime.of(9, 0), LocalTime.of(18, 0), false, 1).get(0).start().getDayOfWeek() == DayOfWeek.MONDAY, "2 h only on Monday");
    }

    static void reminders() throws Exception {
        ZonedDateTime now = ZonedDateTime.of(2026, 12, 11, 8, 52, 0, 0, SP);
        JsonNode soon = ev("a", "Reunião", "2026-12-11T09:00:00-03:00", "2026-12-11T10:00:00-03:00");
        JsonNode later = ev("b", "Almoço", "2026-12-11T12:00:00-03:00", "2026-12-11T13:00:00-03:00");
        JsonNode declined = json("{\"id\":\"c\",\"summary\":\"Não vou\",\"start\":{\"dateTime\":\"2026-12-11T09:00:00-03:00\"},\"end\":{\"dateTime\":\"2026-12-11T09:30:00-03:00\"},"
                + "\"attendees\":[{\"email\":\"eu@x.com\",\"self\":true,\"responseStatus\":\"declined\"}]}");
        JsonNode allDay = json("{\"id\":\"d\",\"summary\":\"Feriado\",\"start\":{\"date\":\"2026-12-11\"},\"end\":{\"date\":\"2026-12-12\"}}");
        var due = CalendarText.due(List.of(soon, later, declined, allDay), now, 10, Set.of(), SP);
        check(due.size() == 1 && due.get(0).path("id").asText().equals("a"), "only the meeting in 8 min: " + due);
        check(CalendarText.due(List.of(soon), now, 10, Set.of(CalendarText.key(soon)), SP).isEmpty(), "told once");
        check(CalendarText.reminder(soon, now, SP).startsWith("Em 8 min (09:00): **Reunião**"), CalendarText.reminder(soon, now, SP));
    }

    // ── A fake Google ────────────────────────────────────────────────────────

    record Req(String method, String path, Map<String, String> query, String body) {}

    static final class FakeGoogle implements AutoCloseable {
        final HttpServer server;
        final List<Req> reqs = new CopyOnWriteArrayList<>();
        final Map<String, List<ObjectNode>> cals = new ConcurrentHashMap<>();
        volatile String challenge;               // from the auth URL the plugin built
        volatile boolean revoked;
        int next = 1;

        FakeGoogle() throws Exception {
            cals.put("eu@x.com", new CopyOnWriteArrayList<>());
            cals.put("work", new CopyOnWriteArrayList<>());
            cals.put("hidden", new CopyOnWriteArrayList<>());
            server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
            server.createContext("/", ex -> {
                String body = new String(ex.getRequestBody().readAllBytes(), StandardCharsets.UTF_8);
                String path = ex.getRequestURI().getRawPath();
                Map<String, String> q = query(ex.getRequestURI().getRawQuery());
                if (ex.getRequestHeaders().getFirst("Content-Type") != null && ex.getRequestHeaders().getFirst("Content-Type").startsWith("application/x-www-form"))
                    q.putAll(query(body));
                reqs.add(new Req(ex.getRequestMethod(), URLDecoder.decode(path, StandardCharsets.UTF_8), q, body));
                int[] status = {200};
                String reply;
                try {
                    reply = route(ex.getRequestMethod(), URLDecoder.decode(path, StandardCharsets.UTF_8), q, body,
                            ex.getRequestHeaders().getFirst("Authorization"), status);
                } catch (Exception e) {
                    status[0] = 500;
                    reply = "{\"error\":{\"message\":\"" + e + "\"}}";
                }
                byte[] b = reply.getBytes(StandardCharsets.UTF_8);
                ex.getResponseHeaders().add("Content-Type", "application/json");
                ex.sendResponseHeaders(status[0], b.length == 0 ? -1 : b.length);
                if (b.length > 0) ex.getResponseBody().write(b);
                ex.close();
            });
            server.start();
        }

        String base() { return "http://127.0.0.1:" + server.getAddress().getPort(); }

        String route(String m, String path, Map<String, String> q, String body, String auth, int[] status) throws Exception {
            if (path.equals("/token")) {
                if (q.get("grant_type").equals("authorization_code")) {
                    if (!"good".equals(q.get("code")) || !GoogleOAuth.challenge(q.get("code_verifier")).equals(challenge)) {
                        status[0] = 400; return "{\"error\":\"invalid_grant\",\"error_description\":\"bad code or verifier\"}";
                    }
                    return "{\"access_token\":\"AT\",\"expires_in\":3600,\"refresh_token\":\"RT\"}";
                }
                if ("RT".equals(q.get("refresh_token")) && !revoked) return "{\"access_token\":\"AT\",\"expires_in\":3600}";
                status[0] = 400; return "{\"error\":\"invalid_grant\",\"error_description\":\"Token has been expired or revoked.\"}";
            }
            if (path.equals("/revoke")) { revoked = true; return "{}"; }
            if (!"Bearer AT".equals(auth)) { status[0] = 401; return "{\"error\":{\"message\":\"unauthenticated\"}}"; }
            if (path.equals("/calendar/v3/users/me/calendarList"))
                return "{\"items\":[{\"id\":\"work\",\"summary\":\"Trabalho\",\"selected\":true,\"accessRole\":\"owner\"},"
                        + "{\"id\":\"hidden\",\"summary\":\"Aniversários\",\"selected\":false,\"accessRole\":\"reader\"},"
                        + "{\"id\":\"eu@x.com\",\"summary\":\"eu@x.com\",\"primary\":true,\"selected\":true,\"accessRole\":\"owner\",\"timeZone\":\"America/Sao_Paulo\"}]}";
            if (path.equals("/calendar/v3/freeBusy")) {
                JsonNode in = json(body);
                ObjectNode out = KernelEvent.MAPPER.createObjectNode();
                ObjectNode cs = out.putObject("calendars");
                for (JsonNode it : in.path("items")) {
                    String id = it.path("id").asText();
                    ObjectNode c = cs.putObject(id);
                    ArrayNode busy = c.putArray("busy");
                    if (id.equals("ana@y.com")) busy.addObject().put("start", "2026-12-14T09:00:00-03:00").put("end", "2026-12-14T12:00:00-03:00");
                    else if (id.equals("stranger@z.com")) c.putArray("errors").addObject().put("reason", "notFound");
                    else for (ObjectNode e : list(id)) if (e.path("start").has("dateTime"))
                        busy.addObject().put("start", e.path("start").path("dateTime").asText()).put("end", e.path("end").path("dateTime").asText());
                }
                return out.toString();
            }
            String[] p = path.substring("/calendar/v3/calendars/".length()).split("/");
            String cal = p[0];
            List<ObjectNode> evs = list(cal);
            if (p.length == 2 && m.equals("GET")) {                                     // events.list
                ZonedDateTime min = ZonedDateTime.parse(q.get("timeMin")), max = ZonedDateTime.parse(q.get("timeMax"));
                ArrayNode items = KernelEvent.MAPPER.createArrayNode();
                evs.stream().filter(e -> CalendarText.at(e.path("end"), SP).isAfter(min) && CalendarText.at(e.path("start"), SP).isBefore(max))
                        .filter(e -> q.get("q") == null || e.toString().toLowerCase().contains(q.get("q").toLowerCase()))
                        .sorted(Comparator.comparing(e -> CalendarText.at(e.path("start"), SP))).forEach(items::add);
                return "{\"items\":" + items + "}";
            }
            if (p.length == 2 && m.equals("POST")) {                                    // events.insert
                ObjectNode e = (ObjectNode) json(body);
                e.put("id", "ev" + (next++)).put("status", "confirmed").put("htmlLink", "https://calendar.google.com/x");
                if (e.has("conferenceData") && "1".equals(q.get("conferenceDataVersion"))) e.put("hangoutLink", "https://meet.google.com/new-meet");
                evs.add(e);
                return e.toString();
            }
            if (p.length == 3 && p[2].equals("quickAdd")) {
                ObjectNode e = (ObjectNode) json("{\"summary\":\"" + q.get("text") + "\",\"start\":{\"dateTime\":\"2026-12-18T15:00:00-03:00\"},\"end\":{\"dateTime\":\"2026-12-18T16:00:00-03:00\"}}");
                e.put("id", "ev" + (next++));
                evs.add(e);
                return e.toString();
            }
            ObjectNode e = evs.stream().filter(x -> x.path("id").asText().equals(p[2])).findFirst().orElse(null);
            if (e == null) { status[0] = 404; return "{\"error\":{\"message\":\"Not Found\"}}"; }
            if (p.length == 4 && p[3].equals("move")) { evs.remove(e); list(q.get("destination")).add(e); return e.toString(); }
            switch (m) {
                case "GET" -> { return e.toString(); }
                case "PATCH" -> { json(body).fields().forEachRemaining(f -> e.set(f.getKey(), f.getValue())); return e.toString(); }
                case "DELETE" -> { evs.remove(e); status[0] = 204; return ""; }
                default -> { status[0] = 405; return "{}"; }
            }
        }

        List<ObjectNode> list(String cal) { return cals.computeIfAbsent(cal.equals("primary") ? "eu@x.com" : cal, k -> new CopyOnWriteArrayList<>()); }

        ObjectNode add(String cal, String id, String title, String start, String end) throws Exception {
            ObjectNode e = (ObjectNode) ev(id, title, start, end);
            list(cal).add(e);
            return e;
        }

        List<Req> named(String method, String pathPart) { return reqs.stream().filter(r -> r.method().equals(method) && r.path().contains(pathPart)).toList(); }

        public void close() { server.stop(0); }
    }

    static Map<String, String> vault;
    static ByteArrayOutputStream bus;

    static FakeGoogle setUp(boolean connected) throws Exception {
        FakeGoogle g = new FakeGoogle();
        GoogleOAuth.AUTH_URL = g.base() + "/auth";
        GoogleOAuth.TOKEN_URL = g.base() + "/token";
        CalendarPlugin.API = g.base() + "/calendar/v3";
        CalendarPlugin.REVOKE = g.base() + "/revoke";
        vault = new ConcurrentHashMap<>(Map.of("GOOGLE_OAUTH_CLIENT_ID", "cid.apps.googleusercontent.com", "GOOGLE_OAUTH_CLIENT_SECRET", "csecret"));
        if (connected) vault.put("GOOGLE_CALENDAR_REFRESH_TOKEN", "RT");
        CalendarPlugin.secretGet = (k, session) -> vault.get(k);
        CalendarPlugin.secretSet = (k, v, session) -> vault.put(k, v);
        CalendarPlugin.statePath = Files.createTempDirectory("gcal").resolve("google-calendar.json");
        CalendarPlugin.accessToken = null;
        CalendarPlugin.calendarsAt = 0;
        closeSignIns();
        CalendarPlugin.saved.clear();
        CalendarPlugin.current = "";
        CalendarPlugin.problem = null;
        CalendarPlugin.upcomingAt = 0;
        CalendarPlugin.told.clear();
        CalendarPlugin.lastBriefing = "";
        CalendarPlugin.overrides = KernelEvent.MAPPER.createObjectNode();
        CalendarPlugin.baseConfig = json("{\"reminderMinutes\":10,\"briefingTime\":\"07:30\",\"workHours\":\"09:00-18:00\"}");
        CalendarText.pt = true;
        bus = new ByteArrayOutputStream();
        CalendarPlugin.bus = bus;
        return g;
    }

    static String busText() { return bus.toString(StandardCharsets.UTF_8); }

    // ── Onboarding ───────────────────────────────────────────────────────────

    @SuppressWarnings("unchecked")
    static void onboardingSteps() throws Exception {
        try (FakeGoogle g = setUp(false)) {
            vault.clear();
            CalendarPlugin.SESSION.set("tg-7");
            var r = (Map<String, Object>) CalendarPlugin.setup(json("{}"));
            check("waiting-for-client-id".equals(r.get("state")) && r.get("nextStep").toString().contains("do not repeat"), "told the assistant: " + r);
            String out = busText();
            check(out.contains("\"type\":\"secret.elicit\"") && out.contains("GOOGLE_OAUTH_CLIENT_ID") && out.contains("tg-7")
                    && out.contains("passo 1 de 3") && out.contains("projectcreate") && out.contains("Publicar app"), "the plugin's own guide: " + out);
            expectError(() -> CalendarPlugin.agenda(json("{}")), "not set up yet");
            vault.put("GOOGLE_OAUTH_CLIENT_ID", "cid");
            bus.reset();
            r = (Map<String, Object>) CalendarPlugin.setup(json("{}"));
            check("waiting-for-client-secret".equals(r.get("state")) && busText().contains("GOOGLE_OAUTH_CLIENT_SECRET") && busText().contains("passo 2 de 3"), "step 2: " + busText());
            CalendarPlugin.SESSION.remove();
            r = (Map<String, Object>) CalendarPlugin.setup(json("{}"));
            check(r.get("guide").toString().contains("passo 2 de 3"), "without a conversation, the guide as text");
            vault.put("GOOGLE_OAUTH_CLIENT_SECRET", "cs");
            bus.reset();
            r = (Map<String, Object>) CalendarPlugin.setup(json("{}"));
            String url = (String) r.get("signInUrl");
            check(url.startsWith(g.base() + "/auth?") && url.contains("code_challenge_method=S256") && url.contains("access_type=offline")
                    && url.contains("redirect_uri=http%3A%2F%2F127.0.0.1%3A") && url.contains("scope=https%3A%2F%2Fwww.googleapis.com%2Fauth%2Fcalendar"), url);
            check(busText().contains("owner.notify") && busText().contains("passo 3 de 3") && busText().contains("Avançado"), "the link sent by the plugin: " + busText());
            bus.reset();
            CalendarPlugin.setup(json("{}"));
            check(!busText().contains("passo 3"), "the same link is not sent twice");
            expectError(() -> CalendarPlugin.agenda(json("{}")), "not connected yet");
            closeSignIns();
        }
    }

    static void signIn() throws Exception {
        try (FakeGoogle g = setUp(false)) {
            @SuppressWarnings("unchecked") var r = (Map<String, Object>) CalendarPlugin.setup(json("{\"action\":\"connect\"}"));
            Map<String, String> q = query(URI.create((String) r.get("signInUrl")).getRawQuery());
            g.challenge = q.get("code_challenge");
            // The browser, after Google: back to the plugin's own listener with the code.
            HttpResponse<String> page = HttpClient.newHttpClient().send(HttpRequest.newBuilder(URI.create(q.get("redirect_uri")
                    + "?state=" + q.get("state") + "&code=good&scope=calendar")).build(), HttpResponse.BodyHandlers.ofString());
            check(page.statusCode() == 200 && page.body().contains("Kiwi + Google Calendar"), "the done page: " + page.body());
            check("RT".equals(vault.get("GOOGLE_CALENDAR_REFRESH_TOKEN")), "refresh token in the vault");
            awaitTrue(() -> busText().contains("Google Calendar conectado (eu@x.com)"), "the owner is told");
            @SuppressWarnings("unchecked") var st = (Map<String, Object>) CalendarPlugin.setup(json("{}"));
            check("connected".equals(st.get("state")) && "eu@x.com".equals(st.get("account")) && "America/Sao_Paulo".equals(st.get("timeZone")), "status: " + st);
            check(((List<?>) st.get("calendars")).get(0).equals("eu@x.com"), "primary first: " + st.get("calendars"));
        }
    }

    static void pastedAddress() throws Exception {
        try (FakeGoogle g = setUp(false)) {
            @SuppressWarnings("unchecked") var r = (Map<String, Object>) CalendarPlugin.setup(json("{\"action\":\"connect\"}"));
            Map<String, String> q = query(URI.create((String) r.get("signInUrl")).getRawQuery());
            g.challenge = q.get("code_challenge");
            expectError(() -> CalendarPlugin.setup(json("{\"action\":\"code\",\"url\":\"http://127.0.0.1:1/?state=forged&code=good\"}")), "state mismatch");
            check(vault.get("GOOGLE_CALENDAR_REFRESH_TOKEN") == null, "nothing stored on a forged state");
            CalendarPlugin.setup(KernelEvent.MAPPER.valueToTree(Map.of("action", "code",
                    "url", q.get("redirect_uri") + "?state=" + q.get("state") + "&code=good&scope=x")));
            check("RT".equals(vault.get("GOOGLE_CALENDAR_REFRESH_TOKEN")), "stored from the pasted address");
        }
    }

    // ── Using it ─────────────────────────────────────────────────────────────

    static String day(int plus, String hm) {
        return LocalDate.now(SP).plusDays(plus) + "T" + hm + ":00" + SP.getRules().getOffset(LocalDate.now(SP).plusDays(plus).atStartOfDay()).toString();
    }

    @SuppressWarnings("unchecked")
    static void agenda() throws Exception {
        try (FakeGoogle g = setUp(true)) {
            g.add("eu@x.com", "a", "Daily", day(0, "09:00"), day(0, "09:30"));
            g.add("work", "b", "Planejamento", day(0, "08:00"), day(0, "08:45"));
            g.add("hidden", "c", "Aniversário do Bob", day(0, "10:00"), day(0, "11:00"));
            g.add("eu@x.com", "d", "Dentista", day(1, "15:00"), day(1, "16:00"));
            var r = (Map<String, Object>) CalendarPlugin.agenda(json("{}"));
            var evs = (List<Map<String, Object>>) r.get("events");
            check(evs.size() == 2 && evs.get(0).get("title").equals("Planejamento") && evs.get(0).get("calendarName").equals("Trabalho"), "today, shown calendars, in order: " + evs);
            check(r.get("text").toString().startsWith("**Hoje (") && r.get("text").toString().contains("08:00–08:45  Planejamento"), r.get("text").toString());
            var two = (Map<String, Object>) CalendarPlugin.agenda(json("{\"days\":2}"));
            check(((List<?>) two.get("events")).size() == 3 && two.get("text").toString().contains("**Amanhã ("), "two days");
            var all = (Map<String, Object>) CalendarPlugin.agenda(json("{\"calendar\":\"all\"}"));
            check(((List<?>) all.get("events")).size() == 3, "all calendars");
            var found = (Map<String, Object>) CalendarPlugin.agenda(json("{\"days\":7,\"query\":\"dentista\"}"));
            check(((List<?>) found.get("events")).size() == 1, "search");
            var one = (Map<String, Object>) CalendarPlugin.agenda(json("{\"calendar\":\"trab\"}"));
            check(((List<?>) one.get("events")).size() == 1, "a calendar by part of its name");
        }
    }

    @SuppressWarnings("unchecked")
    static void create() throws Exception {
        try (FakeGoogle g = setUp(true)) {
            g.add("eu@x.com", "x", "Outra reunião", "2026-12-15T10:30:00-03:00", "2026-12-15T11:30:00-03:00");
            var r = (Map<String, Object>) CalendarPlugin.create(json("{\"title\":\"Revisão\",\"start\":\"2026-12-15T10:00\",\"duration\":45,"
                    + "\"attendees\":[\"ana@y.com\"],\"meet\":true,\"reminders\":[10,60],\"recurrence\":\"weekly;count=4\",\"color\":\"tomato\",\"location\":\"Sala 2\"}"));
            Req post = g.named("POST", "/calendars/primary/events").get(0);
            JsonNode b = json(post.body());
            check(post.query().get("conferenceDataVersion").equals("1") && post.query().get("sendUpdates").equals("all"), "Meet and invitations: " + post.query());
            check(b.path("start").path("dateTime").asText().equals("2026-12-15T10:00-03:00") && b.path("end").path("dateTime").asText().equals("2026-12-15T10:45-03:00")
                    && b.path("start").path("timeZone").asText().equals("America/Sao_Paulo"), "times: " + b);
            check(b.path("conferenceData").path("createRequest").path("conferenceSolutionKey").path("type").asText().equals("hangoutsMeet"), "meet request");
            check(b.path("attendees").get(0).path("email").asText().equals("ana@y.com") && b.path("reminders").path("overrides").size() == 2
                    && b.path("recurrence").get(0).asText().equals("RRULE:FREQ=WEEKLY;COUNT=4") && b.path("colorId").asText().equals("11"), "details: " + b);
            check("https://meet.google.com/new-meet".equals(r.get("meet")) && r.get("start").equals("2026-12-15T10:00"), "answer: " + r);
            check(r.containsKey("conflicts") && r.get("text").toString().contains("⚠️ Conflita com: 10:30–11:30  Outra reunião"), "conflict: " + r.get("text"));
            var allDay = (Map<String, Object>) CalendarPlugin.create(json("{\"title\":\"Férias\",\"start\":\"2026-12-20\",\"end\":\"2026-12-24\",\"calendar\":\"Trabalho\"}"));
            JsonNode ab = json(g.named("POST", "/calendars/work/events").get(0).body());
            check(ab.path("end").path("date").asText().equals("2026-12-25") && allDay.get("end").equals("2026-12-24") && allDay.get("allDay").equals(true), "inclusive end date: " + ab);
            check(g.named("POST", "/calendars/work/events").get(0).query().get("sendUpdates").equals("none"), "no guests, nobody emailed");
            expectError(() -> CalendarPlugin.create(json("{\"title\":\"x\",\"start\":\"2026-12-15T10:00\",\"attendees\":[\"not-an-email\"]}")), "not an email");
            expectError(() -> CalendarPlugin.create(json("{\"title\":\"x\",\"start\":\"2026-12-15T10:00\",\"end\":\"2026-12-15T09:00\"}")), "after 'start'");
        }
    }

    @SuppressWarnings("unchecked")
    static void update() throws Exception {
        try (FakeGoogle g = setUp(true)) {
            ObjectNode e = g.add("eu@x.com", "u1", "1:1", "2026-12-15T10:00:00-03:00", "2026-12-15T10:45:00-03:00");
            e.putArray("attendees").addObject().put("email", "ana@y.com");
            CalendarPlugin.update(json("{\"id\":\"u1\",\"start\":\"2026-12-16T14:00\",\"addAttendees\":[\"bob@y.com\"],\"removeAttendees\":[\"ana@y.com\"]}"));
            Req patch = g.named("PATCH", "/events/u1").get(0);
            JsonNode b = json(patch.body());
            check(b.path("end").path("dateTime").asText().equals("2026-12-16T14:45-03:00"), "45 min kept: " + b);
            check(b.path("attendees").size() == 1 && b.path("attendees").get(0).path("email").asText().equals("bob@y.com"), "guests: " + b.path("attendees"));
            check(patch.query().get("sendUpdates").equals("all"), "guests told");
            var moved = (Map<String, Object>) CalendarPlugin.update(json("{\"id\":\"u1\",\"moveTo\":\"Trabalho\",\"notify\":false}"));
            check(moved.get("calendar").equals("work") && g.cals.get("work").size() == 1, "moved: " + moved);
            expectError(() -> CalendarPlugin.update(json("{\"id\":\"u1\",\"calendar\":\"work\"}")), "nothing to change");
            expectError(() -> CalendarPlugin.update(json("{\"id\":\"nope\",\"title\":\"x\"}")), "not found");
        }
    }

    static void respondDelete() throws Exception {
        try (FakeGoogle g = setUp(true)) {
            ObjectNode inv = g.add("eu@x.com", "i1", "Convite", "2026-12-17T10:00:00-03:00", "2026-12-17T11:00:00-03:00");
            ArrayNode at = inv.putArray("attendees");
            at.addObject().put("email", "boss@y.com").put("organizer", true).put("responseStatus", "accepted");
            at.addObject().put("email", "eu@x.com").put("self", true).put("responseStatus", "needsAction");
            String r = (String) CalendarPlugin.respond(json("{\"id\":\"i1\",\"response\":\"talvez\",\"comment\":\"chego atrasado\"}"));
            JsonNode b = json(g.named("PATCH", "/events/i1").get(0).body());
            check(r.startsWith("❔ Talvez") && b.path("attendees").size() == 2 && b.path("attendees").get(1).path("responseStatus").asText().equals("tentative")
                    && b.path("attendees").get(1).path("comment").asText().equals("chego atrasado") && b.path("attendees").get(0).path("responseStatus").asText().equals("accepted"), "rsvp: " + b);
            g.add("eu@x.com", "own", "Meu", "2026-12-17T12:00:00-03:00", "2026-12-17T13:00:00-03:00");
            expectError(() -> CalendarPlugin.respond(json("{\"id\":\"own\",\"response\":\"accepted\"}")), "not a guest");
            ObjectNode occ = g.add("eu@x.com", "s1_20261218", "Yoga", "2026-12-18T07:00:00-03:00", "2026-12-18T08:00:00-03:00");
            occ.put("recurringEventId", "s1");
            g.add("eu@x.com", "s1", "Yoga (série)", "2026-12-11T07:00:00-03:00", "2026-12-11T08:00:00-03:00");
            String d = (String) CalendarPlugin.delete(json("{\"id\":\"s1_20261218\",\"series\":true}"));
            check(d.contains("toda a série") && g.named("DELETE", "/events/s1").size() == 1 && g.named("DELETE", "/events/s1").get(0).path().endsWith("/s1"), "series: " + d);
            CalendarPlugin.delete(json("{\"id\":\"own\"}"));
            check(g.list("eu@x.com").stream().noneMatch(x -> x.path("id").asText().equals("own")), "one deleted");
            @SuppressWarnings("unchecked") var q = (Map<String, Object>) CalendarPlugin.create(json("{\"text\":\"Dentista sexta 15h\"}"));
            check(q.get("title").equals("Dentista sexta 15h") && g.named("POST", "quickAdd").size() == 1, "quick add: " + q);
        }
    }

    @SuppressWarnings("unchecked")
    static void freeTime() throws Exception {
        try (FakeGoogle g = setUp(true)) {
            g.add("eu@x.com", "m", "Manhã ocupada", "2026-12-14T13:00:00-03:00", "2026-12-14T15:00:00-03:00");
            var r = (Map<String, Object>) CalendarPlugin.free(json("{\"from\":\"2026-12-14T08:00\",\"to\":\"2026-12-14\",\"duration\":60,"
                    + "\"attendees\":[\"ana@y.com\",\"stranger@z.com\"]}"));
            var slots = (List<Map<String, String>>) r.get("slots");
            check(slots.size() == 2 && slots.get(0).get("start").equals("2026-12-14T12:00") && slots.get(0).get("end").equals("2026-12-14T13:00")
                    && slots.get(1).get("start").equals("2026-12-14T15:00") && slots.get(1).get("end").equals("2026-12-14T18:00"), "slots: " + slots);
            check(((List<?>) r.get("unknownCalendars")).contains("stranger@z.com"), "a calendar Google does not share");
            JsonNode q = json(g.named("POST", "/freeBusy").get(0).body());
            check(q.path("items").toString().contains("work") && q.path("items").toString().contains("ana@y.com") && !q.path("items").toString().contains("hidden"), "who: " + q);
        }
    }

    /** The family's rule reads this tag: without it a child could invite people from outside. */
    static void externalTags() throws Exception {
        JsonNode manifest = json(Files.readString(java.nio.file.Path.of("system/google-calendar/plugin.json")));
        for (String c : List.of("create", "update", "delete", "respond")) {
            boolean external = false;
            for (JsonNode cap : manifest.path("capabilities"))
                if (cap.path("name").asText().equals("tool.calendar." + c))
                    for (JsonNode t : cap.path("tags")) external |= t.asText().equals("external");
            check(external, c + " is tagged external");
        }
    }

    static void tick() throws Exception {
        try (FakeGoogle g = setUp(true)) {
            ZonedDateTime now = ZonedDateTime.now(SP);
            g.add("eu@x.com", "soon", "Call com cliente", now.plusMinutes(7).withNano(0).toOffsetDateTime().toString(), now.plusMinutes(37).withNano(0).toOffsetDateTime().toString())
                    .put("hangoutLink", "https://meet.google.com/cli-ent");
            CalendarPlugin.as(null, null, true, () -> CalendarPlugin.agenda(json("{}")));   // reads the calendar's zone: until then the plugin uses the machine's (UTC in the CI)
            CalendarPlugin.overrides.put("briefingTime", now.toLocalTime().withSecond(0).withNano(0).toString().substring(0, 5));
            CalendarPlugin.tick();
            String out = busText();
            check(out.contains("Em 7 min") && out.contains("Call com cliente") && out.contains("meet.google.com/cli-ent"), "reminder: " + out);
            check(out.contains("Sua agenda de hoje (1)"), "morning agenda: " + out);
            int len = busText().length();
            CalendarPlugin.tick();
            check(busText().length() == len, "each told once");
            check(Files.readString(CalendarPlugin.statePath).contains("soon@"), "remembered across restarts");
        }
    }

    static void briefingWindow() {
        java.util.function.BiPredicate<String, String> due = (now, at) -> CalendarPlugin.briefingDue(java.time.LocalTime.parse(now), java.time.LocalTime.parse(at));
        check(due.test("07:30", "07:30") && due.test("10:29", "07:30"), "morning: from its time for three hours");
        check(!due.test("07:29", "07:30") && !due.test("10:30", "07:30"), "morning: not before, not after three hours");
        check(due.test("21:00", "21:00") && due.test("23:59", "21:00") && due.test("23:59", "23:30"), "evening: up to midnight");
        check(!due.test("20:59", "21:00") && !due.test("00:10", "23:30") && !due.test("00:00", "22:00"), "evening: not before, not past midnight");
    }

    static void revoked() throws Exception {
        try (FakeGoogle g = setUp(true)) {
            g.revoked = true;
            expectError(() -> CalendarPlugin.agenda(json("{}")), "Testing");
            @SuppressWarnings("unchecked") var r = (Map<String, Object>) CalendarPlugin.setup(json("{}"));
            check(r.containsKey("signInUrl"), "setup offers a new sign-in");
            closeSignIns();
            g.revoked = false;
            CalendarPlugin.problem = null;
            @SuppressWarnings("unchecked") var d = (Map<String, Object>) CalendarPlugin.setup(json("{\"action\":\"disconnect\"}"));
            check("disconnected".equals(d.get("state")) && g.revoked && "-".equals(vault.get("GOOGLE_CALENDAR_REFRESH_TOKEN")), "revoked and forgotten");
            expectError(() -> CalendarPlugin.agenda(json("{}")), "not connected yet");
            @SuppressWarnings("unchecked") var s = (Map<String, Object>) CalendarPlugin.setup(json("{\"action\":\"settings\",\"reminderMinutes\":0,\"briefingTime\":\"off\",\"workHours\":\"8:00-17:30\"}"));
            check(s.get("reminderMinutes").equals(0) && s.get("briefingTime").equals("off") && s.get("workHours").equals("08:00-17:30"), "settings: " + s);
            closeSignIns();
        }
    }

    static void closeSignIns() {
        CalendarPlugin.signIns.values().forEach(GoogleOAuth.Pending::close);
        CalendarPlugin.signIns.clear();
    }

    // ── Per person (F5) ──────────────────────────────────────────────────────

    /** Each person's own token: the vault stand-in answers by conversation, as the real one does by stamp. */
    @SuppressWarnings("unchecked")
    static void perPerson() throws Exception {
        try (FakeGoogle g = setUp(true)) {
            String rt = "GOOGLE_CALENDAR_REFRESH_TOKEN";
            CalendarPlugin.secretGet = (k, session) -> vault.get("tg-77".equals(session) && k.equals(rt) ? rt + "@ana" : k);
            CalendarPlugin.secretSet = (k, v, session) -> vault.put("tg-77".equals(session) && k.equals(rt) ? rt + "@ana" : k, v);
            Object owner = CalendarPlugin.as(null, null, true, () -> CalendarPlugin.agenda(json("{}")));
            check(owner != null && CalendarPlugin.accessToken != null, "the owner's calendar, connected");
            var err = expect(() -> CalendarPlugin.as("tg-77", "ana", false, () -> CalendarPlugin.agenda(json("{}"))));
            check(err.contains("not connected yet"), "Ana has no token: never the owner's — " + err);
            String inside = CalendarPlugin.as("tg-77", "ana", false, () -> String.valueOf(CalendarPlugin.accessToken));
            check(inside.equals("null"), "and none of his connection while she asks");
            bus.reset();
            var r = (Map<String, Object>) CalendarPlugin.as("tg-77", "ana", false, () -> CalendarPlugin.setup(json("{}")));
            check(r.containsKey("signInUrl") && busText().contains("\\\"to\\\":\\\"ana\\\"") && busText().contains("passo 3 de 3"),
                    "her sign-in link goes to her own conversations: " + busText());
            check(CalendarPlugin.signIns.containsKey("tg-77"), "her sign-in, apart from anyone else's");
            check(CalendarPlugin.as(null, null, true, () -> CalendarPlugin.accessToken) != null, "the owner's connection kept meanwhile");
            vault.remove("GOOGLE_OAUTH_CLIENT_ID");
            var house = expect(() -> CalendarPlugin.as("tg-77", "ana", false, () -> CalendarPlugin.setup(json("{}"))));
            check(house.contains("house's Google client"), "a member never sets the house's Google client: " + house);
            closeSignIns();
        }
    }

    static String expect(CalendarPlugin.Work<Object> w) {
        try { w.run(); } catch (Exception e) { return String.valueOf(e.getMessage()); }
        throw new AssertionError("expected an error");
    }

    // ── Helpers ──────────────────────────────────────────────────────────────

    static CalendarText.Span span(ZonedDateTime a, ZonedDateTime b) { return new CalendarText.Span(a, b); }

    static JsonNode ev(String id, String title, String start, String end) throws Exception {
        return json("{\"id\":\"" + id + "\",\"summary\":\"" + title + "\",\"status\":\"confirmed\",\"start\":{\"dateTime\":\"" + start + "\"},\"end\":{\"dateTime\":\"" + end + "\"}}");
    }

    static JsonNode json(String s) throws Exception { return KernelEvent.MAPPER.readTree(s); }

    static Map<String, String> query(String raw) { return new HashMap<>(GoogleOAuth.query(raw)); }

    interface Body { void run() throws Exception; }
    interface Cond { boolean ok() throws Exception; }

    static void expectError(Body b, String part) {
        try { b.run(); } catch (Exception e) {
            if (String.valueOf(e.getMessage()).contains(part)) return;
            throw new AssertionError("expected an error with '" + part + "', got: " + e.getMessage());
        }
        throw new AssertionError("expected an error with '" + part + "'");
    }

    static void awaitTrue(Cond c, String what) throws Exception {
        long end = System.currentTimeMillis() + 8000;
        while (System.currentTimeMillis() < end) { if (c.ok()) return; Thread.sleep(50); }
        throw new AssertionError("timed out: " + what);
    }

    static void test(String name, Body body) {
        try { body.run(); passed++; System.out.println("  PASS  " + name); }
        catch (Throwable t) { failed++; System.out.println("  FAIL  " + name + " → " + t); }
    }

    static void check(boolean cond, String what) { if (!cond) throw new AssertionError(what); }
}
