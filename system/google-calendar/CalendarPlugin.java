///usr/bin/env jbang "$0" "$@" ; exit $?
//JAVA 21+
//DEPS com.fasterxml.jackson.core:jackson-databind:2.17.2
//DEPS com.fasterxml.jackson.datatype:jackson-datatype-jsr310:2.17.2
//SOURCES ../../../../kernel/KernelEvent.java
//SOURCES ../../../../kernel/Log.java
//SOURCES ../../../../kernel/interceptors/plugin/PluginConfig.java
//SOURCES ../../../../kernel/interceptors/plugin/PluginBase.java
//SOURCES ../../helpers/Workspace.java
//SOURCES ../../helpers/KernelClient.java
//SOURCES ../../helpers/SecretClient.java
//SOURCES GoogleOAuth.java
//SOURCES CalendarText.java

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import java.io.OutputStream;
import java.net.URI;
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.*;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.BiConsumer;
import java.util.function.BiFunction;
import java.util.function.Function;

/**
 * CalendarPlugin — the owner's Google Calendar, from any Kiwi conversation.
 *
 * Onboarding from the chat: the Google "Desktop app" OAuth client (GOOGLE_OAUTH_CLIENT_ID and
 * GOOGLE_OAUTH_CLIENT_SECRET in the vault — a missing one is an error that names it and says where
 * to get it, so the assistant asks for it), then tool.calendar.setup returns a sign-in link; the
 * browser comes back to a loopback listener of this process (GoogleOAuth), and the refresh token
 * goes straight to the vault (GOOGLE_CALENDAR_REFRESH_TOKEN). A system plugin for three reasons:
 * only system plugins may store a secret, the listener must outlive one call, and it reminds.
 *
 * Capabilities (tool.calendar.*): setup, calendars, agenda, get, create, update, delete, respond,
 * free. While connected it also tells the owner (owner.notify) a few minutes before each meeting,
 * with the Meet link, and sends the day's agenda in the morning. State: data/google-calendar.json.
 *
 * Per person (1.1.0): the Google client is the house's (one, set up by who runs the house); each
 * person signs in with her own Google account and her refresh token is hers in the vault
 * ("account": ["pessoal"]), so each one sees only her own calendar. A family calendar is a Google
 * calendar they share. Reminders and the morning agenda stay the owner's.
 */
public class CalendarPlugin {

    static final String SOURCE = "google-calendar";
    static final String CLIENT_ID = "GOOGLE_OAUTH_CLIENT_ID", CLIENT_SECRET = "GOOGLE_OAUTH_CLIENT_SECRET",
                        REFRESH = "GOOGLE_CALENDAR_REFRESH_TOKEN", NONE = "-";
    static final String SCOPE = "https://www.googleapis.com/auth/calendar";
    static volatile String API = "https://www.googleapis.com/calendar/v3";
    static volatile String REVOKE = "https://oauth2.googleapis.com/revoke";
    static final HttpClient HTTP = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(15)).build();

    /**
     * The vault, swappable in the tests: (key, conversation) — the vault answers with that conversation's
     * person's own key (her calendar token) or the house's (the Google client), as plugin.json declares.
     */
    static volatile BiFunction<String, String, String> secretGet = SecretClient::get;
    static volatile TriConsumer secretSet = (k, v, session) -> {
        try {
            KernelClient.Reply r = KernelClient.invoke("secret.set", Map.of("key", k, "value", v), 10_000, session);
            if (r == null || !r.ok()) throw new IllegalStateException("the vault did not store " + k + (r == null ? "" : ": " + r.payload()));
        } catch (RuntimeException e) { throw e; } catch (Exception e) { throw new IllegalStateException(e.getMessage(), e); }
    };

    interface TriConsumer { void accept(String key, String value, String session); }

    static volatile OutputStream bus;

    // ══ Settings and state (plugin.json config, overridden from the chat; data/google-calendar.json) ══

    static volatile Path statePath = Workspace.PROJECT_ROOT.resolve("data").resolve("google-calendar.json");
    static volatile JsonNode baseConfig = KernelEvent.MAPPER.createObjectNode();
    static final Object LOCK = new Object();
    static ObjectNode overrides = KernelEvent.MAPPER.createObjectNode();
    static final Map<String, Long> told = new LinkedHashMap<>();       // reminder key → when told
    static String lastBriefing = "";
    static boolean toldInstalled = false;

    record Settings(int reminderMinutes, String briefingTime, LocalTime workStart, LocalTime workEnd, int defaultMinutes) {}

    static Settings settings() {
        synchronized (LOCK) {
            String[] wh = pick("workHours").asText("09:00-18:00").split("-");
            return new Settings(Math.max(0, pick("reminderMinutes").asInt(10)), pick("briefingTime").asText("07:30").strip(),
                    LocalTime.parse(pad(wh[0])), LocalTime.parse(pad(wh.length > 1 ? wh[1] : "18:00")),
                    Math.max(5, pick("defaultDurationMinutes").asInt(60)));
        }
    }

    static JsonNode pick(String f) { return overrides.has(f) ? overrides.get(f) : baseConfig.path(f); }

    static String pad(String t) { t = t.strip(); return t.length() == 4 ? "0" + t : t; }

    static void load() {
        try {
            if (!Files.isRegularFile(statePath)) return;
            JsonNode j = KernelEvent.MAPPER.readTree(Files.readString(statePath));
            synchronized (LOCK) {
                if (j.path("settings").isObject()) overrides = (ObjectNode) j.get("settings");
                j.path("told").fields().forEachRemaining(e -> told.put(e.getKey(), e.getValue().asLong()));
                lastBriefing = j.path("lastBriefing").asText("");
                toldInstalled = j.path("toldInstalled").asBoolean(false);
            }
        } catch (Exception e) { log("state unreadable (" + e.getMessage() + "), starting fresh"); }
    }

    static void save() {
        try {
            ObjectNode j = KernelEvent.MAPPER.createObjectNode();
            synchronized (LOCK) {
                long cutoff = System.currentTimeMillis() - Duration.ofDays(2).toMillis();
                told.values().removeIf(t -> t < cutoff);
                j.set("settings", overrides.deepCopy());
                ObjectNode t = j.putObject("told");
                told.forEach(t::put);
                j.put("lastBriefing", lastBriefing).put("toldInstalled", toldInstalled);
            }
            Files.createDirectories(statePath.getParent());
            Workspace.writeAtomic(statePath, KernelEvent.MAPPER.writerWithDefaultPrettyPrinter().writeValueAsString(j));
        } catch (Exception e) { log("state not saved: " + e.getMessage()); }
    }

    // ══ Connection: client → authorization → access token ══════════════════════

    /** Sign-ins in progress, one per conversation (two people may sign in at once). */
    static final Map<String, GoogleOAuth.Pending> signIns = new java.util.concurrent.ConcurrentHashMap<>();
    static String signInKey() { String s = SESSION.get(); return s == null ? "" : s; }
    static volatile String accessToken;
    static volatile long accessExpires;
    static volatile String account;                 // the primary calendar id: the owner's address
    static volatile ZoneId zone = ZoneId.systemDefault();
    static volatile String problem;                 // why the saved authorization stopped working

    static String secret(String key) {
        String v = System.getenv(key);
        if (v == null || v.isBlank()) v = secretGet.apply(key, SESSION.get());
        return v == null || v.isBlank() || v.strip().equals(NONE) ? null : v.strip();
    }

    static final String NOT_SET_UP = "Google Calendar is not set up yet: call tool.calendar.setup — the plugin guides the owner itself.";

    static GoogleOAuth oauth() {
        String id = secret(CLIENT_ID), sec = secret(CLIENT_SECRET);
        if (id == null || sec == null) throw new IllegalStateException(NOT_SET_UP);
        return new GoogleOAuth(id, sec, SCOPE);
    }

    // ── Whose calendar: one person at a time (F5) ──
    //
    // Each person signs in with her own Google account; the vault keeps her refresh token as hers.
    // The connection fields above (token, account, zone, problem, calendars) hold one person's at a
    // time: every request and every tick runs under CONN, after swapping in the connection of the
    // refresh token the vault gives for that conversation. This plugin never learns who the person
    // is — her token is her identity here. Without an access policy there is one token, as before.

    /** The conversation that called the capability being handled (for the guide's secure fields, the vault). */
    static final ThreadLocal<String> SESSION = new ThreadLocal<>();
    /** Where this request's own messages go: the asker's area (null: the owner's, as before). */
    static final ThreadLocal<String> TO = new ThreadLocal<>();
    /** True when the asker may set the house's Google client (no policy, or she runs the house). */
    static final ThreadLocal<Boolean> HOUSE = ThreadLocal.withInitial(() -> true);

    record Conn(String accessToken, long accessExpires, String account, ZoneId zone, String problem,
                List<Cal> calendars, long calendarsAt) {}
    static final Object CONN = new Object();
    static final Map<String, Conn> saved = new HashMap<>();
    static String current = "";                     // whose connection the fields hold ("" = not connected)

    /** Swaps in the connection of {@code key} (a refresh token's hash). Under CONN. */
    static void use(String key) {
        if (key.equals(current)) return;
        saved.put(current, new Conn(accessToken, accessExpires, account, zone, problem, calendars, calendarsAt));
        Conn c = saved.getOrDefault(key, new Conn(null, 0, null, ZoneId.systemDefault(), null, List.of(), 0));
        accessToken = c.accessToken(); accessExpires = c.accessExpires(); account = c.account(); zone = c.zone();
        problem = c.problem(); calendars = c.calendars(); calendarsAt = c.calendarsAt();
        upcoming = List.of(); upcomingAt = 0;
        current = key;
    }

    static String keyOf(String refresh) {
        if (refresh == null) return "";
        try {
            byte[] h = java.security.MessageDigest.getInstance("SHA-256").digest(refresh.getBytes(StandardCharsets.UTF_8));
            return HexFormat.of().formatHex(h, 0, 12);
        } catch (Exception e) { return Integer.toHexString(refresh.hashCode()); }
    }

    interface Work<T> { T run() throws Exception; }

    /** Runs {@code work} as the conversation {@code session}'s person, with her connection in the fields. */
    static <T> T as(String session, String to, boolean house, Work<T> work) throws Exception {
        synchronized (CONN) {
            String s0 = SESSION.get(), t0 = TO.get(); boolean h0 = HOUSE.get();
            SESSION.set(session); TO.set(to); HOUSE.set(house);
            try {
                use(keyOf(secret(REFRESH)));
                return work.run();
            } finally {
                SESSION.set(s0); TO.set(t0); HOUSE.set(h0);
            }
        }
    }

    static String idPrompt() {
        return CalendarText.pt ? """
                **Google Calendar — passo 1 de 3: o seu cliente Google** (uma vez só, uns 5 min)
                Abra cada link logado na conta Google da sua agenda:
                1. Crie um projeto (qualquer nome, ex.: Kiwi): https://console.cloud.google.com/projectcreate
                2. Ative a Google Calendar API → **Ativar**: https://console.cloud.google.com/apis/library/calendar-json.googleapis.com
                3. Branding → **Começar**: nome *Kiwi*, seu e-mail, público **Externo** → Criar: https://console.cloud.google.com/auth/branding
                4. Público-alvo → **Publicar app** → Confirmar (sem isso o Google corta o acesso a cada 7 dias): https://console.cloud.google.com/auth/audience
                5. Clientes → **Criar cliente** → tipo **App para computador** (Desktop app) → Criar: https://console.cloud.google.com/auth/clients

                Agora cole aqui o **ID do cliente** (termina em `.apps.googleusercontent.com`)."""
            : """
                **Google Calendar — step 1 of 3: your own Google client** (once, about 5 min)
                Open each link signed in to the Google account of your calendar:
                1. Create a project (any name, e.g. Kiwi): https://console.cloud.google.com/projectcreate
                2. Enable the Google Calendar API → **Enable**: https://console.cloud.google.com/apis/library/calendar-json.googleapis.com
                3. Branding → **Get started**: name *Kiwi*, your email, audience **External** → Create: https://console.cloud.google.com/auth/branding
                4. Audience → **Publish app** → Confirm (without it Google ends the access every 7 days): https://console.cloud.google.com/auth/audience
                5. Clients → **Create client** → type **Desktop app** → Create: https://console.cloud.google.com/auth/clients

                Now paste the **Client ID** here (it ends in `.apps.googleusercontent.com`).""";
    }

    static String secretPrompt() {
        return CalendarText.pt
            ? "**Google Calendar — passo 2 de 3**: cole aqui a **chave secreta do cliente** (Client secret), mostrada ao lado do ID em https://console.cloud.google.com/auth/clients"
            : "**Google Calendar — step 2 of 3**: paste the **Client secret** here, shown beside the ID at https://console.cloud.google.com/auth/clients";
    }

    /** A server with no screen (a VPS): the browser is always on another device, so the pasted address is the way. */
    static final boolean HEADLESS = System.getProperty("os.name", "").toLowerCase().contains("linux")
            && System.getenv("DISPLAY") == null && System.getenv("WAYLAND_DISPLAY") == null;

    static String linkText(String url) {
        String finish = CalendarText.pt
            ? (HEADLESS
                ? "O Kiwi roda num servidor (VPS): no fim, a última página **não vai carregar** — é normal. Copie o endereço dela (começa com `http://127.0.0.1`) e mande aqui."
                : "No computador que roda o Kiwi, termina sozinho. Se o Kiwi roda em outra máquina (uma VPS) ou você abriu no celular, a última página não carrega: copie o endereço dela (começa com `http://127.0.0.1`) e mande aqui.")
            : (HEADLESS
                ? "Kiwi runs on a server (VPS): at the end the last page **will not load** — that is expected. Copy its address (it starts with `http://127.0.0.1`) and send it here."
                : "On the computer that runs Kiwi it finishes by itself. If Kiwi runs on another machine (a VPS) or you opened it on a phone, the last page will not load: copy its address (it starts with `http://127.0.0.1`) and send it here.");
        return CalendarText.pt
            ? "**Google Calendar — passo 3 de 3**: entre com a sua conta Google:\n" + url
              + "\n\nSe aparecer *\"O Google não verificou este app\"*: é o seu próprio app → **Avançado** → **Acessar Kiwi (não seguro)** → **Continuar**."
              + "\n" + finish + " O link vale 15 min."
            : "**Google Calendar — step 3 of 3**: sign in with your Google account:\n" + url
              + "\n\nIf you see *\"Google hasn't verified this app\"*: it is your own app → **Advanced** → **Go to Kiwi (unsafe)** → **Continue**."
              + "\n" + finish + " The link is valid for 15 min.";
    }

    static final String TOLD = "The owner already received the exact step-by-step message from this plugin, with links%s. Do not ask for "
            + "any secret yourself and do not repeat or summarize the steps: reply in one short line that the steps are in the message "
            + "above. When you are told the secret was saved, call tool.calendar.setup again: it sends the next step itself.";

    /** Opens the channel's secure field for {@code key} in the conversation, with this plugin's own words. */
    static void elicit(String session, String key, String prompt) {
        OutputStream out = bus;
        if (out == null) return;
        PluginBase.publishSafe(KernelEvent.withSession("secret.elicit",
                KernelEvent.MAPPER.valueToTree(Map.of("sessionId", session, "key", key, "prompt", prompt)).toString(), SOURCE, session), out);
    }

    /**
     * The client is missing: open the channel's secure field for the next secret, with the guide in this
     * plugin's own words. Once it is saved the channel asks the assistant to retry, which brings the next step.
     */
    static Object guide(String session) {
        boolean noId = secret(CLIENT_ID) == null;
        String key = noId ? CLIENT_ID : CLIENT_SECRET, text = noId ? idPrompt() : secretPrompt();
        if (session == null || session.isBlank())           // no conversation (a workflow): the guide as text
            return Map.of("state", "needs-google-client", "key", key, "guide", text,
                    "nextStep", "Show the owner the guide as it is; the secret goes in with the secret elicitation tool (" + key
                            + "), then call tool.calendar.setup again.");
        elicit(session, key, text);
        return Map.of("state", noId ? "waiting-for-client-id" : "waiting-for-client-secret", "key", key,
                "nextStep", String.format(TOLD, " and a secure field for the " + (noId ? "Client ID" : "Client secret")));
    }


    static final String NOT_CONNECTED = "Google Calendar is not connected yet: call tool.calendar.setup (it guides the owner step by step).";

    /** A valid access token, refreshed when needed; an error that says what to do otherwise. */
    static synchronized String token() throws Exception {
        if (accessToken != null && System.currentTimeMillis() < accessExpires - 60_000) return accessToken;
        GoogleOAuth o = oauth();
        String refresh = secret(REFRESH);
        if (refresh == null) throw new IllegalStateException(NOT_CONNECTED);
        try {
            JsonNode t = o.refresh(refresh);
            accessToken = t.path("access_token").asText();
            accessExpires = System.currentTimeMillis() + t.path("expires_in").asLong(3600) * 1000;
            problem = null;
            return accessToken;
        } catch (GoogleOAuth.Revoked e) {
            problem = "Google no longer accepts the saved authorization (revoked, unused for 6 months, or the Google app is still in "
                    + "'Testing', which ends it every 7 days — publish it at https://console.cloud.google.com/auth/audience). "
                    + "Call tool.calendar.setup with action connect to sign in again.";
            throw new IllegalStateException(problem);
        }
    }

    // ══ Calendar API ══════════════════════════════════════════════════════════

    static JsonNode api(String method, String path, Object body) throws Exception {
        for (int attempt = 0; ; attempt++) {
            HttpRequest.Builder b = HttpRequest.newBuilder(URI.create(API + path)).timeout(Duration.ofSeconds(30))
                    .header("Authorization", "Bearer " + token()).header("Accept", "application/json");
            if (body == null) b.method(method, HttpRequest.BodyPublishers.noBody());
            else b.header("Content-Type", "application/json")
                  .method(method, HttpRequest.BodyPublishers.ofString(KernelEvent.MAPPER.writeValueAsString(body)));
            HttpResponse<String> r = HTTP.send(b.build(), HttpResponse.BodyHandlers.ofString());
            int s = r.statusCode();
            if (s / 100 == 2) return r.body().isBlank() ? KernelEvent.MAPPER.createObjectNode() : KernelEvent.MAPPER.readTree(r.body());
            JsonNode err = r.body().isBlank() ? KernelEvent.MAPPER.createObjectNode() : KernelEvent.MAPPER.readTree(r.body());
            String reason = err.path("error").path("errors").path(0).path("reason").asText("");
            String msg = err.path("error").path("message").asText(r.body());
            if (s == 401 && attempt == 0) { accessToken = null; continue; }
            if ((s == 429 || s >= 500 || reason.contains("ateLimitExceeded")) && attempt < 2) { Thread.sleep(1500L << attempt); continue; }
            if (s == 403 && msg.toLowerCase(Locale.ROOT).contains("has not been used") || reason.equals("accessNotConfigured"))
                throw new IllegalStateException("the Google Calendar API is not enabled in the owner's Google project: "
                        + "https://console.cloud.google.com/apis/library/calendar-json.googleapis.com → Enable, then try again");
            if (s == 404) throw new IllegalArgumentException("not found (" + path.replaceAll("\\?.*", "") + "): check the event id and its calendar");
            throw new IllegalStateException("Google Calendar " + s + ": " + msg);
        }
    }

    static String enc(String s) { return URLEncoder.encode(s, StandardCharsets.UTF_8).replace("+", "%20"); }

    // ── Calendars ────────────────────────────────────────────────────────────

    record Cal(String id, String name, boolean primary, boolean selected, String role, String zone) {}

    static volatile List<Cal> calendars = List.of();
    static volatile long calendarsAt;

    static List<Cal> calendars() throws Exception {
        if (System.currentTimeMillis() - calendarsAt < 300_000 && !calendars.isEmpty()) return calendars;
        List<Cal> out = new ArrayList<>();
        String page = null;
        do {
            JsonNode r = api("GET", "/users/me/calendarList?maxResults=250" + (page == null ? "" : "&pageToken=" + enc(page)), null);
            for (JsonNode c : r.path("items"))
                out.add(new Cal(c.path("id").asText(), c.path("summaryOverride").asText(c.path("summary").asText()),
                        c.path("primary").asBoolean(false), c.path("selected").asBoolean(false), c.path("accessRole").asText(),
                        c.path("timeZone").asText(null)));
            page = r.path("nextPageToken").asText(null);
        } while (page != null);
        out.sort(Comparator.comparing((Cal c) -> !c.primary()).thenComparing(Cal::name, String.CASE_INSENSITIVE_ORDER));
        calendars = out;
        calendarsAt = System.currentTimeMillis();
        for (Cal c : out) if (c.primary()) { account = c.id(); if (c.zone() != null) zone = ZoneId.of(c.zone()); }
        return out;
    }

    /** A calendar named by id, by name (any case), "primary" or nothing (primary). */
    static String calendarId(String given) throws Exception {
        if (given == null || given.isBlank() || given.equalsIgnoreCase("primary")) return "primary";
        String g = given.strip();
        for (Cal c : calendars()) if (c.id().equals(g)) return c.id();
        for (Cal c : calendars()) if (c.name().equalsIgnoreCase(g)) return c.id();
        for (Cal c : calendars()) if (c.name().toLowerCase(Locale.ROOT).contains(g.toLowerCase(Locale.ROOT))) return c.id();
        throw new IllegalArgumentException("no calendar called '" + g + "' (" + calendars().stream().map(Cal::name).toList() + ")");
    }

    static String calendarName(String id) {
        for (Cal c : calendars) if (c.id().equals(id)) return c.name();
        return id;
    }

    // ── Events ───────────────────────────────────────────────────────────────

    /** Events of one calendar between two instants, recurring ones expanded, in start order. */
    static List<JsonNode> events(String cal, ZonedDateTime from, ZonedDateTime to, String q, int max) throws Exception {
        List<JsonNode> out = new ArrayList<>();
        String page = null;
        do {
            String path = "/calendars/" + enc(cal) + "/events?singleEvents=true&orderBy=startTime&maxResults=" + Math.min(250, max)
                    + "&timeMin=" + enc(from.toOffsetDateTime().toString()) + "&timeMax=" + enc(to.toOffsetDateTime().toString())
                    + (q == null || q.isBlank() ? "" : "&q=" + enc(q)) + (page == null ? "" : "&pageToken=" + enc(page));
            JsonNode r = api("GET", path, null);
            for (JsonNode e : r.path("items")) {
                ((ObjectNode) e).put("calendarId", cal);
                out.add(e);
            }
            page = out.size() < max ? r.path("nextPageToken").asText(null) : null;
        } while (page != null);
        return out;
    }

    /** Events of several calendars merged in start order. */
    static List<JsonNode> merged(Collection<String> cals, ZonedDateTime from, ZonedDateTime to, String q, int max) throws Exception {
        List<JsonNode> all = new ArrayList<>();
        for (String c : cals) all.addAll(events(c, from, to, q, max));
        all.removeIf(e -> "cancelled".equals(e.path("status").asText()));
        all.sort(Comparator.comparing(e -> CalendarText.at(e.path("start"), zone)));
        return all.size() > max ? new ArrayList<>(all.subList(0, max)) : all;
    }

    /** The calendars the owner shows in Google Calendar (selected), the primary always among them. */
    static List<String> shownCalendars() throws Exception {
        List<String> ids = new ArrayList<>();
        for (Cal c : calendars()) if (c.primary() || c.selected()) ids.add(c.id());
        if (ids.isEmpty()) ids.add("primary");
        return ids;
    }

    /** What an agent needs of an event: compact, with the ids to act on it. */
    static Map<String, Object> view(JsonNode e) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("id", e.path("id").asText());
        String cal = e.path("calendarId").asText("primary");
        m.put("calendar", cal);
        m.put("calendarName", calendarName(cal));
        m.put("title", e.path("summary").asText(""));
        boolean allDay = CalendarText.allDay(e);
        m.put("allDay", allDay);
        if (allDay) {
            m.put("start", e.path("start").path("date").asText());
            m.put("end", LocalDate.parse(e.path("end").path("date").asText()).minusDays(1).toString());   // inclusive, as people say it
        } else {
            m.put("start", CalendarText.at(e.path("start"), zone).toLocalDateTime().toString());
            m.put("end", CalendarText.at(e.path("end"), zone).toLocalDateTime().toString());
        }
        if (e.hasNonNull("location")) m.put("location", e.path("location").asText());
        String meet = CalendarText.meetOf(e);
        if (meet != null) m.put("meet", meet);
        if (e.path("attendees").size() > 0) {
            List<String> who = new ArrayList<>();
            for (JsonNode a : e.path("attendees"))
                who.add(a.path("email").asText() + " (" + a.path("responseStatus").asText("?") + (a.path("organizer").asBoolean(false) ? ", organizer" : "") + ")");
            m.put("attendees", who);
        }
        String me = CalendarText.myResponse(e);
        if (me != null) m.put("myResponse", me);
        if (e.hasNonNull("recurringEventId")) m.put("seriesId", e.path("recurringEventId").asText());
        if (e.path("recurrence").size() > 0) m.put("recurrence", e.path("recurrence").get(0).asText());
        if (!"default".equals(e.path("eventType").asText("default"))) m.put("type", e.path("eventType").asText());
        if (e.hasNonNull("htmlLink")) m.put("link", e.path("htmlLink").asText());
        return m;
    }

    // ══ Capabilities ══════════════════════════════════════════════════════════

    interface Cap { Object run(JsonNode in) throws Exception; }

    static final Map<String, Cap> ROUTES = Map.of(
            "capability.tool.calendar.setup", CalendarPlugin::setup,
            "capability.tool.calendar.calendars", in -> listCalendars(),
            "capability.tool.calendar.agenda", CalendarPlugin::agenda,
            "capability.tool.calendar.get", CalendarPlugin::get,
            "capability.tool.calendar.create", CalendarPlugin::create,
            "capability.tool.calendar.update", CalendarPlugin::update,
            "capability.tool.calendar.delete", CalendarPlugin::delete,
            "capability.tool.calendar.respond", CalendarPlugin::respond,
            "capability.tool.calendar.free", CalendarPlugin::free);

    // ── setup ────────────────────────────────────────────────────────────────

    static final String DONE_PAGE = """
            <style>body{font:18px system-ui;display:grid;place-items:center;height:90vh;background:#f4f8f2;color:#1d3b1d}
            .c{text-align:center}.k{font-size:72px;animation:pop .6s ease-out}
            @keyframes pop{0%{transform:scale(.2) rotate(-30deg);opacity:0}70%{transform:scale(1.2)}100%{transform:scale(1)}}
            .bar{height:6px;width:240px;background:#d8e8d0;border-radius:3px;margin:18px auto;overflow:hidden}
            .bar i{display:block;height:100%;width:0;background:#3c9a3c;animation:fill 1.2s .3s forwards}
            @keyframes fill{to{width:100%}}</style>
            <div class=c><div class=k>🥝📅</div><h2>Kiwi + Google Calendar</h2><div class=bar><i></i></div>
            <p>Connected — you can close this tab. / Conectado — pode fechar esta aba.</p></div>""";

    static Object setup(JsonNode in) throws Exception {
        String action = in.path("action").asText("status").strip().toLowerCase(Locale.ROOT);
        switch (action) {
            case "settings" -> { return settingsChange(in); }
            case "disconnect" -> { return disconnect(); }
            case "code" -> { return redeem(in.path("url").asText("")); }
            default -> { }
        }
        if (secret(CLIENT_ID) == null || secret(CLIENT_SECRET) == null) {
            if (!HOUSE.get())
                throw new IllegalStateException("the house's Google client is not set up yet: only who runs the house sets it up "
                        + "(tool.calendar.setup in their own conversation); then each person signs in with her own Google account");
            return guide(SESSION.get());
        }
        GoogleOAuth o = oauth();
        if (action.equals("connect") || secret(REFRESH) == null || problem != null) {
            GoogleOAuth.Pending pending = signIns.get(signInKey());
            boolean fresh = action.equals("connect") || pending == null || pending.expired();
            if (fresh) {
                pending = startAuthorization(o);
                notifyOwner("📅", linkText(pending.url));
            }
            return Map.of("state", "waiting-for-sign-in", "signInUrl", pending.url, "validMinutes", 15,
                    "nextStep", String.format(TOLD, " (step 3: the sign-in link" + (fresh ? "" : ", sent a moment ago") + ")")
                            + " If the owner then sends an address starting with http://127.0.0.1, call tool.calendar.setup with "
                            + "action 'code' and url = that address.");
        }
        Map<String, Object> r = new LinkedHashMap<>();
        token();
        List<Cal> cals = calendars();
        ZonedDateTime now = ZonedDateTime.now(zone);
        r.put("state", "connected");
        r.put("account", account);
        r.put("timeZone", zone.getId());
        r.put("calendars", cals.stream().map(Cal::name).toList());
        r.put("eventsToday", merged(shownCalendars(), now.toLocalDate().atStartOfDay(zone), now.toLocalDate().plusDays(1).atStartOfDay(zone), null, 100).size());
        Settings s = settings();
        r.put("reminderMinutes", s.reminderMinutes());
        r.put("briefingTime", s.briefingTime().isBlank() ? "off" : s.briefingTime());
        r.put("workHours", s.workStart() + "-" + s.workEnd());
        r.put("nextStep", "Google Calendar is ready: agenda, create, update, delete, respond and free work now. Settings change with "
                + "action 'settings' (reminderMinutes, briefingTime HH:MM or 'off', workHours HH:MM-HH:MM).");
        return r;
    }

    /** A sign-in for this conversation; its answer comes back on the listener's thread, as the same person. */
    static GoogleOAuth.Pending startAuthorization(GoogleOAuth o) throws Exception {
        String key = signInKey(), session = SESSION.get(), to = TO.get();
        boolean house = HOUSE.get();
        GoogleOAuth.Pending old = signIns.remove(key);
        if (old != null) old.close();
        GoogleOAuth.Pending p = o.start(Duration.ofMinutes(15).toMillis(),
                t -> { try { as(session, to, house, () -> { stored(t); return null; }); } catch (Exception e) { log("sign-in: " + e.getMessage()); } },
                err -> { try { as(session, to, house, () -> { notifyOwner("⚠️", "Google Calendar: " + err); return null; }); } catch (Exception ignored) { } },
                DONE_PAGE);
        signIns.put(key, p);
        Thread.ofVirtual().start(() -> {                               // the listener closes itself after 15 min
            try { Thread.sleep(Duration.ofMinutes(16)); } catch (InterruptedException ignored) { }
            if (p.expired()) { p.close(); signIns.remove(key, p); }
        });
        return p;
    }

    /** The token response of a finished sign-in: the refresh token to the vault (hers), she is told. Under CONN. */
    static void stored(JsonNode t) {
        String refresh = t.path("refresh_token").asText();
        secretSet.accept(REFRESH, refresh, SESSION.get());
        use(keyOf(refresh));
        accessToken = t.path("access_token").asText(null);
        accessExpires = System.currentTimeMillis() + t.path("expires_in").asLong(3600) * 1000;
        problem = null;
        calendarsAt = 0;
        GoogleOAuth.Pending p = signIns.remove(signInKey());
        if (p != null) Thread.ofVirtual().start(() -> { try { Thread.sleep(2000); } catch (InterruptedException ignored) { } p.close(); });
        String session = SESSION.get(), to = TO.get();
        boolean house = HOUSE.get();
        Thread.ofVirtual().start(() -> {
            try {
                as(session, to, house, () -> { afterSignIn(); return null; });
            } catch (Exception e) { log("after sign-in: " + e.getMessage()); }
        });
    }

    /** Tells her what is still on today's agenda, right after she signed in. Under CONN. */
    static void afterSignIn() throws Exception {
        {
            {
                calendars();
                ZonedDateTime now = ZonedDateTime.now(zone);
                List<JsonNode> today = merged(shownCalendars(), now, now.toLocalDate().plusDays(1).atStartOfDay(zone), null, 50);
                notifyOwner("📅", (CalendarText.pt ? "Google Calendar conectado (" + account + "). " : "Google Calendar connected (" + account + "). ")
                        + (today.isEmpty() ? (CalendarText.pt ? "Nada mais na agenda hoje." : "Nothing else on today's agenda.")
                                           : (CalendarText.pt ? "Ainda hoje:\n" : "Still today:\n") + CalendarText.agenda(today, zone, now.toLocalDate())));
            }
        }
    }

    static Object redeem(String url) throws Exception {
        if (url.isBlank()) throw new IllegalArgumentException("'url' is required: the address of the page the browser ended on");
        GoogleOAuth.Pending p = signIns.get(signInKey());
        if (p == null) throw new IllegalStateException("no sign-in in progress in this conversation: call tool.calendar.setup with action connect first");
        stored(oauth().redeem(p, url));
        return Map.of("state", "connected", "nextStep", "Google Calendar is connected; the owner is being told what is on today's agenda.");
    }

    static Object disconnect() throws Exception {
        String refresh = secret(REFRESH);
        if (refresh != null) {
            try {
                HTTP.send(HttpRequest.newBuilder(URI.create(REVOKE + "?token=" + enc(refresh))).timeout(Duration.ofSeconds(15))
                        .header("Content-Type", "application/x-www-form-urlencoded").POST(HttpRequest.BodyPublishers.noBody()).build(),
                        HttpResponse.BodyHandlers.discarding());
            } catch (Exception e) { log("revoke: " + e.getMessage()); }
            secretSet.accept(REFRESH, NONE, SESSION.get());
        }
        accessToken = null;
        account = null;
        saved.remove(current);
        current = "";
        return Map.of("state", "disconnected", "nextStep", "Kiwi's access to Google Calendar was revoked. Connect again with tool.calendar.setup.");
    }

    static Object settingsChange(JsonNode in) {
        synchronized (LOCK) {
            if (in.has("reminderMinutes")) {
                int m = in.path("reminderMinutes").asInt(-1);
                if (m < 0 || m > 240) throw new IllegalArgumentException("reminderMinutes must be 0 (off) to 240");
                overrides.put("reminderMinutes", m);
            }
            if (in.has("briefingTime")) {
                String b = in.path("briefingTime").asText("").strip();
                if (b.equalsIgnoreCase("off") || b.isEmpty()) b = "";
                else if (!b.matches("\\d{1,2}:\\d{2}")) throw new IllegalArgumentException("briefingTime must be HH:MM or 'off'");
                else b = pad(b);
                overrides.put("briefingTime", b);
            }
            if (in.has("workHours")) {
                String w = in.path("workHours").asText("").strip();
                if (!w.matches("\\d{1,2}:\\d{2}-\\d{1,2}:\\d{2}")) throw new IllegalArgumentException("workHours must be HH:MM-HH:MM");
                overrides.put("workHours", w);
            }
        }
        save();
        Settings s = settings();
        return Map.of("reminderMinutes", s.reminderMinutes(), "briefingTime", s.briefingTime().isBlank() ? "off" : s.briefingTime(),
                "workHours", s.workStart() + "-" + s.workEnd());
    }

    // ── read ─────────────────────────────────────────────────────────────────

    static Object listCalendars() throws Exception {
        calendarsAt = 0;
        List<Map<String, Object>> out = new ArrayList<>();
        for (Cal c : calendars())
            out.add(Map.of("id", c.id(), "name", c.name(), "primary", c.primary(), "shown", c.selected(), "access", c.role(),
                    "timeZone", c.zone() == null ? zone.getId() : c.zone()));
        return out;
    }

    static Object agenda(JsonNode in) throws Exception {
        token();
        calendars();
        ZonedDateTime now = ZonedDateTime.now(zone);
        ZonedDateTime from = in.hasNonNull("from") ? startOf(CalendarText.parse(in.path("from").asText(), zone)) : now.toLocalDate().atStartOfDay(zone);
        ZonedDateTime to;
        if (in.hasNonNull("to")) {
            CalendarText.When w = CalendarText.parse(in.path("to").asText(), zone);
            to = w.allDay() ? w.date().plusDays(1).atStartOfDay(zone) : w.time();
        } else to = from.toLocalDate().plusDays(Math.max(1, Math.min(366, in.path("days").asInt(1)))).atStartOfDay(zone);
        if (!to.isAfter(from)) throw new IllegalArgumentException("'to' must be after 'from'");
        int max = Math.max(1, Math.min(500, in.path("max").asInt(100)));
        String cal = in.path("calendar").asText("");
        List<String> cals = cal.isBlank() ? shownCalendars() : cal.equalsIgnoreCase("all") ? calendars().stream().map(Cal::id).toList() : List.of(calendarId(cal));
        List<JsonNode> list = merged(cals, from, to, in.path("query").asText(null), max);
        Map<String, Object> r = new LinkedHashMap<>();
        r.put("text", CalendarText.agenda(list, zone, now.toLocalDate()));
        r.put("events", list.stream().map(CalendarPlugin::view).toList());
        r.put("timeZone", zone.getId());
        return r;
    }

    static ZonedDateTime startOf(CalendarText.When w) { return w.allDay() ? w.date().atStartOfDay(zone) : w.time(); }

    static JsonNode fetch(String cal, String id) throws Exception {
        JsonNode e = api("GET", "/calendars/" + enc(cal) + "/events/" + enc(id), null);
        ((ObjectNode) e).put("calendarId", cal);
        return e;
    }

    static Object get(JsonNode in) throws Exception {
        String cal = calendarId(in.path("calendar").asText(""));
        JsonNode e = fetch(cal, required(in, "id"));
        Map<String, Object> v = view(e);
        String d = e.path("description").asText("");
        if (!d.isBlank()) v.put("description", d.length() > 3000 ? d.substring(0, 3000) + "…" : d);
        if (e.path("reminders").path("overrides").size() > 0) {
            List<Integer> mins = new ArrayList<>();
            e.path("reminders").path("overrides").forEach(o -> mins.add(o.path("minutes").asInt()));
            v.put("reminders", mins);
        }
        if (e.hasNonNull("organizer")) v.put("organizer", e.path("organizer").path("email").asText());
        return v;
    }

    // ── write ────────────────────────────────────────────────────────────────

    static String required(JsonNode in, String f) {
        String v = in.path(f).asText("").strip();
        if (v.isEmpty()) throw new IllegalArgumentException("'" + f + "' is required");
        return v;
    }

    static List<String> list(JsonNode n) {
        List<String> out = new ArrayList<>();
        if (n.isArray()) n.forEach(x -> { if (!x.asText("").isBlank()) out.add(x.asText().strip()); });
        else if (n.isTextual()) for (String s : n.asText().split("[,;]")) if (!s.isBlank()) out.add(s.strip());
        for (String e : out) if (!e.matches("[^@\\s]+@[^@\\s]+\\.[^@\\s]+")) throw new IllegalArgumentException("'" + e + "' is not an email address");
        return out;
    }

    /** start/end (or duration) of a create/update into the body; returns the start when given. */
    static void times(JsonNode in, ObjectNode body, JsonNode existing) {
        if (!in.hasNonNull("start") && !in.hasNonNull("end") && !in.hasNonNull("duration")) return;
        CalendarText.When start = in.hasNonNull("start") ? CalendarText.parse(in.path("start").asText(), zone)
                : existing != null ? whenOf(existing.path("start"), existing) : null;
        if (start == null) throw new IllegalArgumentException("'start' is required");
        Map<String, Object> s = CalendarText.apiTime(start, zone), e;
        if (in.hasNonNull("end")) {
            CalendarText.When end = CalendarText.parse(in.path("end").asText(), zone);
            if (start.allDay() != end.allDay()) throw new IllegalArgumentException("start and end must both be dates or both date-times");
            if (end.allDay()) end = new CalendarText.When(end.date().plusDays(1), null);      // the end date is inclusive for people
            e = CalendarText.apiTime(end, zone);
            if (!start.allDay() && !end.time().isAfter(start.time())) throw new IllegalArgumentException("'end' must be after 'start'");
        } else if (start.allDay()) {
            int days = existing != null && CalendarText.allDay(existing)
                    ? (int) Duration.between(CalendarText.at(existing.path("start"), zone), CalendarText.at(existing.path("end"), zone)).toDays() : 1;
            e = Map.of("date", start.date().plusDays(Math.max(1, days)).toString());
        } else {
            long minutes = in.hasNonNull("duration") ? in.path("duration").asLong()
                    : existing != null && !CalendarText.allDay(existing)
                        ? Duration.between(CalendarText.at(existing.path("start"), zone), CalendarText.at(existing.path("end"), zone)).toMinutes()
                        : settings().defaultMinutes();
            if (minutes < 1 || minutes > 60 * 24 * 14) throw new IllegalArgumentException("duration must be 1 to 20160 minutes");
            e = CalendarText.apiTime(new CalendarText.When(null, start.time().plusMinutes(minutes)), zone);
        }
        body.set("start", KernelEvent.MAPPER.valueToTree(s));
        body.set("end", KernelEvent.MAPPER.valueToTree(e));
    }

    static CalendarText.When whenOf(JsonNode t, JsonNode event) {
        return CalendarText.allDay(event) ? new CalendarText.When(LocalDate.parse(t.path("date").asText()), null)
                                          : new CalendarText.When(null, CalendarText.at(t, zone));
    }

    /** The fields shared by create and update (only those given). */
    static boolean details(JsonNode in, ObjectNode body) {
        if (in.has("title")) body.put("summary", in.path("title").asText());
        if (in.has("description")) body.put("description", in.path("description").asText());
        if (in.has("location")) body.put("location", in.path("location").asText());
        if (in.hasNonNull("color")) body.put("colorId", CalendarText.colorId(in.path("color").asText()));
        if (in.has("busy")) body.put("transparency", in.path("busy").asBoolean(true) ? "opaque" : "transparent");
        if (in.hasNonNull("visibility")) {
            String v = in.path("visibility").asText().toLowerCase(Locale.ROOT);
            if (!Set.of("default", "public", "private").contains(v)) throw new IllegalArgumentException("visibility must be default, public or private");
            body.put("visibility", v);
        }
        if (in.has("recurrence")) {
            List<String> rr = CalendarText.recurrence(in.path("recurrence").asText(""));
            body.set("recurrence", KernelEvent.MAPPER.valueToTree(rr == null ? List.of() : rr));
        }
        if (in.has("reminders")) {
            ObjectNode rem = body.putObject("reminders");
            if (in.path("reminders").isTextual() && in.path("reminders").asText().equalsIgnoreCase("default")) rem.put("useDefault", true);
            else {
                rem.put("useDefault", false);
                ArrayNode o = rem.putArray("overrides");
                for (JsonNode m : in.path("reminders")) {
                    int min = m.asInt(-1);
                    if (min < 0 || min > 40320) throw new IllegalArgumentException("reminders are minutes before the start, 0 to 40320");
                    if (o.size() < 5) o.addObject().put("method", "popup").put("minutes", min);
                }
            }
        }
        boolean meet = in.path("meet").asBoolean(false);
        if (meet) body.putObject("conferenceData").putObject("createRequest").put("requestId", UUID.randomUUID().toString())
                .putObject("conferenceSolutionKey").put("type", "hangoutsMeet");
        return meet;
    }

    static String sendUpdates(JsonNode in, boolean hasGuests) {
        if (!hasGuests) return "none";
        return in.path("notify").asBoolean(true) ? "all" : "none";
    }

    static Object create(JsonNode in) throws Exception {
        token();
        calendars();
        String cal = calendarId(in.path("calendar").asText(""));
        JsonNode created;
        if (in.hasNonNull("text") && !in.hasNonNull("start")) {
            created = api("POST", "/calendars/" + enc(cal) + "/events/quickAdd?sendUpdates=none&text=" + enc(in.path("text").asText()), null);
        } else {
            ObjectNode body = KernelEvent.MAPPER.createObjectNode();
            body.put("summary", in.path("title").asText(in.path("text").asText("")));
            if (body.path("summary").asText().isBlank()) throw new IllegalArgumentException("'title' is required (or 'text' for a quick add)");
            times(in, body, null);
            if (!body.has("start")) throw new IllegalArgumentException("'start' is required (YYYY-MM-DDTHH:MM, or YYYY-MM-DD for all day)");
            boolean meet = details(in, body);
            String kind = in.path("kind").asText("event").toLowerCase(Locale.ROOT);
            switch (kind) {
                case "event", "default" -> { }
                case "focus" -> { body.put("eventType", "focusTime"); body.putObject("focusTimeProperties").put("chatStatus", "doNotDisturb")
                                      .put("autoDeclineMode", "declineOnlyNewConflictingInvitations"); }
                case "outofoffice", "out-of-office", "ooo" -> { body.put("eventType", "outOfOffice"); body.putObject("outOfOfficeProperties")
                                      .put("autoDeclineMode", "declineOnlyNewConflictingInvitations"); }
                default -> throw new IllegalArgumentException("kind must be event, focus or outOfOffice");
            }
            List<String> guests = list(in.path("attendees"));
            if (!guests.isEmpty()) {
                ArrayNode a = body.putArray("attendees");
                guests.forEach(g -> a.addObject().put("email", g));
            }
            created = api("POST", "/calendars/" + enc(cal) + "/events?conferenceDataVersion=" + (meet ? 1 : 0)
                    + "&sendUpdates=" + sendUpdates(in, !guests.isEmpty()), body);
        }
        ((ObjectNode) created).put("calendarId", cal);
        Map<String, Object> r = new LinkedHashMap<>(view(created));
        List<String> clash = conflicts(created);
        if (!clash.isEmpty()) r.put("conflicts", clash);
        r.put("text", "✅ " + CalendarText.line(created, zone) + (clash.isEmpty() ? "" : (CalendarText.pt ? "\n⚠️ Conflita com: " : "\n⚠️ Overlaps: ") + String.join("; ", clash)));
        return r;
    }

    /** Other events of the shown calendars overlapping this one (a timed, busy event only). */
    static List<String> conflicts(JsonNode e) {
        try {
            if (CalendarText.allDay(e) || "transparent".equals(e.path("transparency").asText())) return List.of();
            ZonedDateTime s = CalendarText.at(e.path("start"), zone), en = CalendarText.at(e.path("end"), zone);
            List<String> out = new ArrayList<>();
            for (JsonNode o : merged(shownCalendars(), s, en, null, 20)) {
                if (o.path("id").asText().equals(e.path("id").asText()) || CalendarText.allDay(o)
                        || "transparent".equals(o.path("transparency").asText()) || "declined".equals(CalendarText.myResponse(o))) continue;
                out.add(CalendarText.line(o, zone));
            }
            return out;
        } catch (Exception ex) { return List.of(); }
    }

    static Object update(JsonNode in) throws Exception {
        token();
        calendars();
        String cal = calendarId(in.path("calendar").asText(""));
        String id = required(in, "id");
        JsonNode existing = fetch(cal, id);
        ObjectNode body = KernelEvent.MAPPER.createObjectNode();
        times(in, body, existing);
        boolean meet = details(in, body);
        List<String> add = list(in.path("addAttendees")), remove = list(in.path("removeAttendees"));
        boolean guestsChanged = !add.isEmpty() || !remove.isEmpty();
        if (guestsChanged) {
            ArrayNode a = body.putArray("attendees");
            Set<String> seen = new HashSet<>();
            for (JsonNode x : existing.path("attendees")) {
                String em = x.path("email").asText().toLowerCase(Locale.ROOT);
                if (remove.stream().anyMatch(r -> r.equalsIgnoreCase(em))) continue;
                a.add(x);
                seen.add(em);
            }
            for (String g : add) if (seen.add(g.toLowerCase(Locale.ROOT))) a.addObject().put("email", g);
        }
        JsonNode result = existing;
        boolean hasGuests = existing.path("attendees").size() > 0 || !add.isEmpty();
        if (!body.isEmpty())
            result = api("PATCH", "/calendars/" + enc(cal) + "/events/" + enc(id) + "?conferenceDataVersion=" + (meet ? 1 : 0)
                    + "&sendUpdates=" + sendUpdates(in, hasGuests), body);
        String target = cal;
        if (in.hasNonNull("moveTo")) {
            target = calendarId(in.path("moveTo").asText());
            if (!target.equals(cal))
                result = api("POST", "/calendars/" + enc(cal) + "/events/" + enc(id) + "/move?destination=" + enc(target)
                        + "&sendUpdates=" + sendUpdates(in, hasGuests), null);
        }
        if (body.isEmpty() && target.equals(cal)) throw new IllegalArgumentException("nothing to change: give a field to update (title, start, end, duration, location, description, attendees, meet, reminders, color, recurrence, busy, visibility) or moveTo");
        ((ObjectNode) result).put("calendarId", target);
        Map<String, Object> r = new LinkedHashMap<>(view(result));
        r.put("text", "✏️ " + CalendarText.line(result, zone));
        return r;
    }

    static Object delete(JsonNode in) throws Exception {
        String cal = calendarId(in.path("calendar").asText(""));
        String id = required(in, "id");
        JsonNode e = fetch(cal, id);
        String target = in.path("series").asBoolean(false) && e.hasNonNull("recurringEventId") ? e.path("recurringEventId").asText() : id;
        api("DELETE", "/calendars/" + enc(cal) + "/events/" + enc(target) + "?sendUpdates=" + sendUpdates(in, e.path("attendees").size() > 0), null);
        return "🗑️ " + (CalendarText.pt ? "Removido: " : "Deleted: ") + e.path("summary").asText("")
                + (target.equals(id) ? "" : (CalendarText.pt ? " (toda a série)" : " (the whole series)"));
    }

    static Object respond(JsonNode in) throws Exception {
        String cal = calendarId(in.path("calendar").asText(""));
        String id = required(in, "id");
        String answer = switch (required(in, "response").toLowerCase(Locale.ROOT)) {
            case "accepted", "accept", "yes", "sim" -> "accepted";
            case "declined", "decline", "no", "não", "nao" -> "declined";
            case "tentative", "maybe", "talvez" -> "tentative";
            default -> throw new IllegalArgumentException("response must be accepted, declined or tentative");
        };
        JsonNode e = fetch(cal, id);
        ArrayNode attendees = e.path("attendees").isArray() ? ((ArrayNode) e.path("attendees")).deepCopy() : KernelEvent.MAPPER.createArrayNode();
        boolean found = false;
        for (JsonNode a : attendees)
            if (a.path("self").asBoolean(false)) {
                ((ObjectNode) a).put("responseStatus", answer);
                if (in.hasNonNull("comment")) ((ObjectNode) a).put("comment", in.path("comment").asText());
                found = true;
            }
        if (!found) throw new IllegalArgumentException("the owner is not a guest of '" + e.path("summary").asText() + "' (nothing to answer)");
        ObjectNode body = KernelEvent.MAPPER.createObjectNode();
        body.set("attendees", attendees);
        api("PATCH", "/calendars/" + enc(cal) + "/events/" + enc(id) + "?sendUpdates=" + (in.path("notify").asBoolean(true) ? "all" : "none"), body);
        String word = switch (answer) {
            case "accepted" -> CalendarText.pt ? "Aceito" : "Accepted";
            case "declined" -> CalendarText.pt ? "Recusado" : "Declined";
            default -> CalendarText.pt ? "Talvez" : "Maybe";
        };
        return (answer.equals("declined") ? "❌ " : answer.equals("accepted") ? "✅ " : "❔ ") + word + ": " + e.path("summary").asText("");
    }

    static Object free(JsonNode in) throws Exception {
        token();
        calendars();
        ZonedDateTime now = ZonedDateTime.now(zone);
        ZonedDateTime from = in.hasNonNull("from") ? startOf(CalendarText.parse(in.path("from").asText(), zone)) : now;
        ZonedDateTime to;
        if (in.hasNonNull("to")) {
            CalendarText.When w = CalendarText.parse(in.path("to").asText(), zone);
            to = w.allDay() ? w.date().plusDays(1).atStartOfDay(zone) : w.time();
        } else to = from.toLocalDate().plusDays(Math.max(1, Math.min(60, in.path("days").asInt(7)))).atStartOfDay(zone);
        int minutes = Math.max(5, Math.min(1440, in.path("duration").asInt(30)));
        Settings s = settings();
        LocalTime ws = s.workStart(), we = s.workEnd();
        if (in.hasNonNull("hours")) {
            String[] h = in.path("hours").asText().split("-");
            ws = LocalTime.parse(pad(h[0]));
            we = LocalTime.parse(pad(h[1]));
        }
        List<String> who = new ArrayList<>(shownCalendars());
        who.addAll(list(in.path("attendees")));
        ObjectNode q = KernelEvent.MAPPER.createObjectNode();
        q.put("timeMin", from.toOffsetDateTime().toString()).put("timeMax", to.toOffsetDateTime().toString()).put("timeZone", zone.getId());
        ArrayNode items = q.putArray("items");
        who.forEach(w -> items.addObject().put("id", w));
        JsonNode fb = api("POST", "/freeBusy", q);
        List<CalendarText.Span> busy = new ArrayList<>();
        List<String> unknown = new ArrayList<>();
        fb.path("calendars").fields().forEachRemaining(c -> {
            if (c.getValue().path("errors").size() > 0) unknown.add(c.getKey());
            for (JsonNode b : c.getValue().path("busy"))
                busy.add(new CalendarText.Span(OffsetDateTime.parse(b.path("start").asText()).atZoneSameInstant(zone),
                        OffsetDateTime.parse(b.path("end").asText()).atZoneSameInstant(zone)));
        });
        List<CalendarText.Span> slots = CalendarText.freeSlots(busy, from, to, minutes, ws, we, in.path("weekends").asBoolean(false),
                Math.max(1, Math.min(30, in.path("max").asInt(10))));
        Map<String, Object> r = new LinkedHashMap<>();
        r.put("text", CalendarText.slots(slots, now.toLocalDate()));
        r.put("slots", slots.stream().map(x -> Map.of("start", x.start().toLocalDateTime().toString(), "end", x.end().toLocalDateTime().toString())).toList());
        if (!unknown.isEmpty()) r.put("unknownCalendars", unknown);       // a guest whose calendar is not shared
        r.put("timeZone", zone.getId());
        return r;
    }

    // ══ Reminders and the morning agenda ══════════════════════════════════════

    static volatile List<JsonNode> upcoming = List.of();
    static volatile long upcomingAt;

    /**
     * The day's agenda goes out from its time for up to three hours, within the same day: a time at
     * 21:00 or later has its window up to midnight (the three hours would otherwise wrap and never hold).
     */
    static boolean briefingDue(LocalTime now, LocalTime at) {
        LocalTime end = at.plusHours(3);
        return !now.isBefore(at) && (end.isBefore(at) || now.isBefore(end));
    }

    /** Once a minute: due reminders, the morning briefing. Quiet until connected. */
    static void tick() {
        try {
            as(null, null, true, () -> { tickOwner(); return null; });         // reminders: the owner's calendar (F5)
        } catch (Exception e) {
            log("tick: " + e.getMessage());
        }
    }

    static void tickOwner() {
        try {
            if (accessToken == null && secret(REFRESH) == null) return;     // not connected: stay quiet
            Settings s = settings();
            ZonedDateTime now = ZonedDateTime.now(zone);
            if (s.reminderMinutes() > 0) {
                if (System.currentTimeMillis() - upcomingAt > 300_000) {
                    upcoming = merged(shownCalendars(), now.minusMinutes(2), now.plusHours(6), null, 200);
                    upcomingAt = System.currentTimeMillis();
                }
                Set<String> already;
                synchronized (LOCK) { already = new HashSet<>(told.keySet()); }
                List<JsonNode> due = CalendarText.due(upcoming, now, s.reminderMinutes(), already, zone);
                for (JsonNode e : due) {
                    notifyOwner("📅", CalendarText.reminder(e, now, zone));
                    synchronized (LOCK) { told.put(CalendarText.key(e), System.currentTimeMillis()); }
                }
                if (!due.isEmpty()) save();
            }
            if (!s.briefingTime().isBlank() && !now.toLocalDate().toString().equals(lastBriefing)
                    && briefingDue(now.toLocalTime(), LocalTime.parse(s.briefingTime()))) {
                List<JsonNode> today = merged(shownCalendars(), now.toLocalDate().atStartOfDay(zone), now.toLocalDate().plusDays(1).atStartOfDay(zone), null, 50);
                notifyOwner("☀️", today.isEmpty() ? (CalendarText.pt ? "Agenda de hoje livre." : "Nothing on today's agenda.")
                        : (CalendarText.pt ? "Sua agenda de hoje (" : "Today's agenda (") + today.size() + "):\n" + CalendarText.agenda(today, zone, now.toLocalDate()));
                synchronized (LOCK) { lastBriefing = now.toLocalDate().toString(); }
                save();
            }
        } catch (Exception e) {
            log("tick: " + e.getMessage());
        }
    }

    /** Once, while nothing is set up: tell the owner how to start. */
    static void announceInstalled() {
        if (toldInstalled || secret(REFRESH) != null) return;
        toldInstalled = true;
        save();
        notifyOwner("📅", CalendarText.pt
                ? "Google Calendar instalado. Para ligar, diga \"conectar o Google Calendar\" — eu guio você (uns 5 minutos, uma vez só)."
                : "Google Calendar installed. To turn it on, say \"connect Google Calendar\" — I will guide you (about 5 minutes, once).");
    }

    // ══ Bus ══════════════════════════════════════════════════════════════════

    static void notifyOwner(String icon, String text) {
        OutputStream out = bus;
        if (out == null) return;
        Map<String, String> n = new LinkedHashMap<>(Map.of("text", text, "icon", icon));
        if (TO.get() != null) n.put("to", TO.get());                     // the asker's own conversations
        PluginBase.publishSafe(KernelEvent.of("owner.notify", KernelEvent.MAPPER.valueToTree(n).toString(), SOURCE), out);
    }

    static void handle(String json, OutputStream out) throws Exception {
        bus = out;
        KernelEvent event = KernelEvent.MAPPER.readValue(json, KernelEvent.class);
        Cap cap = ROUTES.get(event.type());
        if (cap == null) return;
        Thread.ofVirtual().start(() -> {
            String type, body;
            try {
                JsonNode p = KernelEvent.MAPPER.readTree(event.payload());
                JsonNode who = p.path("principal");                          // the kernel's stamp (F2); none: as before
                boolean stamped = who.isObject() && !who.path("primary").asBoolean(false);
                String to = stamped && !who.path("home").asText("").isBlank() ? who.path("home").asText() : null;
                boolean house = !who.isObject() || who.path("guarded").asBoolean(false);
                Object r = as(event.sessionId(), to, house, () -> cap.run(p.has("input") ? p.path("input") : p));
                type = "capability.result";
                body = KernelEvent.MAPPER.writeValueAsString(r instanceof String s ? Map.of("result", s) : Map.of("result", r));
            } catch (Exception e) {
                type = "capability.error";
                body = Optional.ofNullable(e.getMessage()).map(m -> KernelEvent.MAPPER.valueToTree(Map.of("reason", "google-calendar: " + m)).toString())
                        .orElse("{\"reason\":\"google-calendar: " + e.getClass().getSimpleName() + "\"}");
            }
            PluginBase.publishSafe(KernelEvent.withCorrelation(type, body, SOURCE, event.correlationId(), event.sessionId()), out);
        });
    }

    static void log(String m) { System.out.println("[GOOGLE-CALENDAR] " + m); }

    static final AtomicBoolean started = new AtomicBoolean();
    static final ScheduledExecutorService TIMER = Executors.newSingleThreadScheduledExecutor(Thread.ofVirtual().factory());

    public static void main(String[] args) throws Exception {
        JsonNode cfg = PluginConfig.load("plugin.json").raw().path("config");
        baseConfig = cfg;
        String lang = cfg.path("language").asText("auto");
        if (lang.equals("pt") || lang.equals("en")) CalendarText.pt = lang.equals("pt");
        load();
        PluginBase.run("plugin.json", KernelEvent.DEFAULT_SOCKET, CalendarPlugin::handle, out -> {
            bus = out;
            if (!started.compareAndSet(false, true)) return;
            TIMER.schedule(CalendarPlugin::announceInstalled, 20, TimeUnit.SECONDS);
            TIMER.scheduleAtFixedRate(CalendarPlugin::tick, 30, 60, TimeUnit.SECONDS);
        });
    }
}
