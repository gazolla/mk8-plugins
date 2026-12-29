///usr/bin/env jbang "$0" "$@" ; exit $?
//JAVA 26+
//DEPS com.fasterxml.jackson.core:jackson-databind:2.17.2
//DEPS com.fasterxml.jackson.datatype:jackson-datatype-jsr310:2.17.2
//SOURCES ../../../../kernel/KernelEvent.java
//SOURCES ../../../../kernel/interceptors/plugin/PluginConfig.java
//SOURCES ../../../../kernel/interceptors/plugin/PluginBase.java
//SOURCES ../../helpers/Workspace.java
//SOURCES ../../helpers/Reach.java

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import java.io.OutputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.*;
import java.time.format.DateTimeFormatter;
import java.util.*;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.Supplier;

/**
 * CarePlugin (family-care) — the house's care, reminded on time (docs/kiwi/family-f6-plano.md §3).
 *
 *   care.med.add   {what, times[], days?[], to?, escalate?, after?}  a medicine: 💊 at each time, with
 *                  "Visto" = taken; not confirmed in `after` minutes (30) → ⚠️ once to `escalate`
 *   care.chore.add {task, people[], every, time?}   a chore in turns: 🧹 to whose turn it is,
 *                  "Visto" = done; a point each time it is done
 *   care.date.add  {when, what, to?, before?[]}     🎂 a date to remember, days ahead (7, 1, 0)
 *   care.done      {id?}       "tomei" / "fiz": her open medicine or chore of today
 *   care.list      {kind?, days?}  what is hers (and her spaces'); dates: the next ones
 *   care.score     {id?}       the chores' scoreboard
 *   care.reset     {id}        a chore's scoreboard back to zero
 *   care.remove    {id}        removes one of hers
 *
 * Generic: who asks comes from the kernel's "principal" stamp; whom she may remind, from person.list
 * (Reach.java). Without a stamp everything is the owner's (Kiwi alone). Notices are owner.notify
 * {to, ack}; the channels answer notice.ack {id}. One clock tick a minute. State: data/family-care.json.
 */
public class CarePlugin {

    static final String SOURCE = "family-care";
    static final DateTimeFormatter HM = DateTimeFormatter.ofPattern("HH:mm");
    static final DateTimeFormatter DM = DateTimeFormatter.ofPattern("dd/MM");
    static final List<String> DAYS = List.of("seg", "ter", "qua", "qui", "sex", "sab", "dom");
    static final int DEFAULT_AFTER = 30, KEEP_DAYS = 60;

    static volatile Path file = Workspace.PROJECT_ROOT.resolve("data").resolve("family-care.json");
    static volatile Supplier<ZonedDateTime> clock = ZonedDateTime::now;
    static volatile String dateHour = "09:00";
    static volatile OutputStream bus;
    static final Object LOCK = new Object();

    // ══ Store ════════════════════════════════════════════════════════════════

    static ObjectNode load() throws Exception {
        ObjectNode s = Files.isRegularFile(file) ? (ObjectNode) KernelEvent.MAPPER.readTree(Files.readString(file))
                                                 : KernelEvent.MAPPER.createObjectNode();
        for (String a : List.of("meds", "chores", "dates")) if (!s.path(a).isArray()) s.putArray(a);
        for (String o : List.of("doses", "rounds", "told")) if (!s.path(o).isObject()) s.putObject(o);
        return s;
    }

    static void save(ObjectNode s) throws Exception {
        Files.createDirectories(file.getParent());
        Workspace.writeAtomic(file, KernelEvent.MAPPER.writerWithDefaultPrettyPrinter().writeValueAsString(s));
    }

    static Set<String> ids(ObjectNode s) {
        Set<String> t = new HashSet<>();
        for (String a : List.of("meds", "chores", "dates")) s.path(a).forEach(i -> t.add(i.path("id").asText()));
        s.path("doses").forEach(d -> t.add(d.path("ack").asText()));
        s.path("rounds").forEach(r -> t.add(r.path("ack").asText()));
        return t;
    }

    // ══ Capabilities ═════════════════════════════════════════════════════════

    /** One request: payload {input, principal?}; session = its conversation. Under LOCK. */
    static Object run(String cap, JsonNode payload, String session) throws Exception {
        JsonNode in = payload.has("input") ? payload.path("input") : payload;
        Reach.Who who = Reach.who(payload);
        if (who.shared() && !cap.equals("care.done") && !cap.equals("care.list") && !cap.equals("care.score"))
            throw new IllegalArgumentException("care reminders are set up in a private conversation");
        synchronized (LOCK) {
            ObjectNode s = load();
            Object r = switch (cap) {
                case "care.med.add"   -> medAdd(s, who, Reach.directory(who, session), in);
                case "care.chore.add" -> choreAdd(s, who, Reach.directory(who, session), in);
                case "care.date.add"  -> dateAdd(s, who, Reach.directory(who, session), in);
                case "care.done"      -> done(s, who, in.path("id").asText(""));
                case "care.list"      -> list(s, who, in.path("kind").asText(""), in.path("days").asInt(30));
                case "care.score"     -> score(s, who, in.path("id").asText(""));
                case "care.reset"     -> reset(s, who, in.path("id").asText(""));
                case "care.remove"    -> remove(s, who, in.path("id").asText(""));
                default -> throw new IllegalArgumentException("unknown capability " + cap);
            };
            save(s);
            return r;
        }
    }

    // ── Medicines ──

    static String medAdd(ObjectNode s, Reach.Who who, Reach.Directory d, JsonNode in) {
        String what = in.path("what").asText("").strip();
        if (what.isEmpty()) throw new IllegalArgumentException("what is required: the medicine and dose, e.g. 'Losartana 50 mg (vó)'");
        List<String> times = times(in.path("times"));
        if (times.isEmpty()) throw new IllegalArgumentException("times is required: e.g. [\"08:00\", \"20:00\"]");
        String to = Reach.target(who, d, in.path("to").asText(""));
        String esc = in.path("escalate").asText("").isBlank() ? null : Reach.target(who, d, in.path("escalate").asText(""));
        int after = in.path("after").asInt(DEFAULT_AFTER);
        if (after < 5 || after > 24 * 60) throw new IllegalArgumentException("after is 5 to 1440 minutes");
        ObjectNode m = ((ArrayNode) s.get("meds")).addObject().put("id", Reach.newId("m", ids(s))).put("what", what)
                .put("by", who.self() == null ? "" : who.self()).put("after", after);
        times.forEach(m.putArray("times")::add);
        days(in.path("days")).forEach(m.putArray("days")::add);
        put(m, "to", to);
        put(m, "escalate", esc);
        return "💊 " + what + " — " + String.join(", ", times) + daysText(m) + ", para " + Reach.name(d, to)
                + (esc == null ? "" : "; sem confirmação em " + after + " min, aviso a " + Reach.name(d, esc))
                + " (id " + m.path("id").asText() + ").";
    }

    // ── Chores ──

    static String choreAdd(ObjectNode s, Reach.Who who, Reach.Directory d, JsonNode in) {
        String task = in.path("task").asText("").strip();
        if (task.isEmpty()) throw new IllegalArgumentException("task is required, e.g. 'lavar a louça'");
        List<String> people = new ArrayList<>();
        for (JsonNode p : in.path("people")) {
            String t = Reach.target(who, d, p.asText());
            if (t != null && d.spaces().containsKey(t)) throw new IllegalArgumentException(p.asText() + " is a space: list the people in turn");
            people.add(t == null ? "" : t);
        }
        if (people.isEmpty()) people.add(who.self() == null ? "" : who.self());
        String every = every(in.path("every").asText("diario"));
        List<String> time = times(in.path("time").isMissingNode() ? KernelEvent.MAPPER.createArrayNode().add("09:00")
                : KernelEvent.MAPPER.createArrayNode().add(in.path("time").asText("09:00")));
        ObjectNode c = ((ArrayNode) s.get("chores")).addObject().put("id", Reach.newId("t", ids(s))).put("task", task)
                .put("every", every).put("time", time.get(0)).put("turn", 0).put("by", who.self() == null ? "" : who.self());
        people.forEach(c.putArray("people")::add);
        return "🧹 " + task + " — " + everyText(every) + " às " + time.get(0) + ", em turnos: "
                + String.join(" → ", people.stream().map(p -> Reach.name(d, p.isEmpty() ? null : p)).toList())
                + " (id " + c.path("id").asText() + ").";
    }

    // ── Dates ──

    static String dateAdd(ObjectNode s, Reach.Who who, Reach.Directory d, JsonNode in) {
        String when = in.path("when").asText("").strip(), what = in.path("what").asText("").strip();
        if (what.isEmpty()) throw new IllegalArgumentException("what is required, e.g. 'aniversário da Ana'");
        if (!when.matches("(\\d{4}-)?\\d{2}-\\d{2}")) throw new IllegalArgumentException("when is MM-dd or yyyy-MM-dd (with the year, the age is told)");
        MonthDay.parse("--" + when.substring(when.length() - 5));                // valid day
        String to = Reach.target(who, d, in.path("to").asText(""));
        List<Integer> before = new ArrayList<>();
        in.path("before").forEach(b -> before.add(b.asInt()));
        if (before.isEmpty()) before.addAll(List.of(7, 1, 0));
        if (before.stream().anyMatch(b -> b < 0 || b > 60)) throw new IllegalArgumentException("before is 0 to 60 days");
        ObjectNode x = ((ArrayNode) s.get("dates")).addObject().put("id", Reach.newId("d", ids(s))).put("when", when).put("what", what)
                .put("by", who.self() == null ? "" : who.self());
        put(x, "to", to);
        before.forEach(x.putArray("before")::add);
        return "🎂 " + what + " — " + when + ", aviso " + before + " dias antes, para " + Reach.name(d, to) + " (id " + x.path("id").asText() + ").";
    }

    // ── Taken / done ──

    /** "tomei"/"fiz": an open occurrence of today that is hers (her own, or of one of her spaces); id narrows it. */
    static String done(ObjectNode s, Reach.Who who, String id) {
        String today = clock.get().toLocalDate().toString();
        for (var e : iterable(s.get("doses").fields())) {
            ObjectNode dose = (ObjectNode) e.getValue();
            if (!e.getKey().contains("@" + today) || dose.has("taken")) continue;
            ObjectNode med = find(s, "meds", e.getKey().substring(0, e.getKey().indexOf('@')));
            if (med == null || (!id.isBlank() && !id.equals(med.path("id").asText()))) continue;
            if (!Reach.sees(who, med.path("to").asText(null), med.path("by").asText(null))) continue;
            dose.put("taken", clock.get().toLocalTime().format(HM)).put("takenBy", who.stamped() ? who.name() : "");
            return "✅ " + med.path("what").asText() + " (" + e.getKey().substring(e.getKey().length() - 5) + ") confirmado.";
        }
        for (var e : iterable(s.get("rounds").fields())) {
            ObjectNode round = (ObjectNode) e.getValue();
            if (!e.getKey().endsWith("@" + today) || round.path("done").asBoolean(false)) continue;
            ObjectNode chore = find(s, "chores", e.getKey().substring(0, e.getKey().indexOf('@')));
            if (chore == null || (!id.isBlank() && !id.equals(chore.path("id").asText()))) continue;
            String turn = round.path("who").asText("");
            if (who.stamped() && !turn.equals(who.id()) && !id.equals(chore.path("id").asText())) continue;
            round.put("done", true);
            return "✅ " + chore.path("task").asText() + " feito — ponto para " + (turn.isEmpty() ? "você" : turn) + ".";
        }
        throw new IllegalArgumentException("nothing of yours open today" + (id.isBlank() ? "" : " for " + id));
    }

    /** notice.ack {id}: the "Visto" of a medicine (taken) or a chore (done). True when it was one of ours. */
    static boolean ack(String ackId) throws Exception {
        synchronized (LOCK) {
            ObjectNode s = load();
            String now = clock.get().toLocalTime().format(HM);
            for (JsonNode d : s.get("doses")) if (d.path("ack").asText().equals(ackId)) {
                if (!d.has("taken")) ((ObjectNode) d).put("taken", now);
                save(s);
                return true;
            }
            for (JsonNode r : s.get("rounds")) if (r.path("ack").asText().equals(ackId)) {
                ((ObjectNode) r).put("done", true);
                save(s);
                return true;
            }
            return false;
        }
    }

    // ── Lists, scoreboard ──

    static String list(ObjectNode s, Reach.Who who, String kind, int days) {
        StringBuilder sb = new StringBuilder();
        String today = clock.get().toLocalDate().toString();
        if (kind.isBlank() || kind.startsWith("med") || kind.startsWith("rem")) for (JsonNode m : s.get("meds")) {
            if (!visible(who, m)) continue;
            List<String> status = new ArrayList<>();
            for (JsonNode t : m.path("times")) {
                JsonNode dose = s.get("doses").get(m.path("id").asText() + "@" + today + "T" + t.asText());
                status.add(t.asText() + (dose == null ? "" : dose.has("taken") ? " ✅" : " ⏳"));
            }
            sb.append("💊 ").append(m.path("id").asText()).append(" ").append(m.path("what").asText()).append(" — ")
              .append(String.join(", ", status)).append(daysText((ObjectNode) m)).append('\n');
        }
        if (kind.isBlank() || kind.startsWith("chore") || kind.startsWith("tarefa")) for (JsonNode c : s.get("chores")) {
            if (!visible(who, c)) continue;
            JsonNode round = s.get("rounds").get(c.path("id").asText() + "@" + today);
            sb.append("🧹 ").append(c.path("id").asText()).append(" ").append(c.path("task").asText()).append(" — ")
              .append(everyText(c.path("every").asText())).append(" às ").append(c.path("time").asText())
              .append(round == null ? "" : "; hoje: " + round.path("who").asText() + (round.path("done").asBoolean() ? " ✅" : " ⏳"))
              .append('\n');
        }
        if (kind.isBlank() || kind.startsWith("dat")) {
            LocalDate t = clock.get().toLocalDate();
            List<Map.Entry<LocalDate, JsonNode>> next = new ArrayList<>();
            for (JsonNode x : s.get("dates")) if (visible(who, x)) next.add(Map.entry(nextOf(x.path("when").asText(), t), x));
            next.sort(Map.Entry.comparingByKey());
            for (var e : next) if (!e.getKey().isAfter(t.plusDays(days)))
                sb.append("🎂 ").append(e.getValue().path("id").asText()).append(" ").append(e.getKey().format(DM)).append(" ")
                  .append(e.getValue().path("what").asText()).append(age(e.getValue().path("when").asText(), e.getKey())).append('\n');
        }
        return sb.isEmpty() ? "Nada cadastrado." : sb.toString().strip();
    }

    static String score(ObjectNode s, Reach.Who who, String id) {
        StringBuilder sb = new StringBuilder();
        for (JsonNode c : s.get("chores")) {
            if (!visible(who, c) || (!id.isBlank() && !id.equals(c.path("id").asText()))) continue;
            Map<String, int[]> board = new LinkedHashMap<>();
            c.path("people").forEach(p -> board.put(p.asText(), new int[2]));
            String today = clock.get().toLocalDate().toString();
            for (var e : iterable(s.get("rounds").fields())) {
                if (!e.getKey().startsWith(c.path("id").asText() + "@")) continue;
                int[] b = board.computeIfAbsent(e.getValue().path("who").asText(), k -> new int[2]);
                if (e.getValue().path("done").asBoolean(false)) b[0]++;
                else if (!e.getKey().endsWith("@" + today)) b[1]++;                  // today's may still be done
            }
            sb.append("🏆 ").append(c.path("task").asText()).append(":\n");
            board.entrySet().stream().sorted((a, b) -> b.getValue()[0] - a.getValue()[0]).forEach(e ->
                    sb.append("  ").append(e.getKey().isEmpty() ? "você" : e.getKey()).append(": ").append(e.getValue()[0])
                      .append(e.getValue()[1] > 0 ? " (" + e.getValue()[1] + " não feita" + (e.getValue()[1] > 1 ? "s" : "") + ")" : "").append('\n'));
        }
        return sb.isEmpty() ? "Nenhum rodízio." : sb.toString().strip();
    }

    static String reset(ObjectNode s, Reach.Who who, String id) {
        ObjectNode c = find(s, "chores", id);
        if (c == null || !visible(who, c)) throw new IllegalArgumentException("no chore " + id + " of yours");
        Iterator<String> it = s.get("rounds").fieldNames();
        List<String> gone = new ArrayList<>();
        while (it.hasNext()) { String k = it.next(); if (k.startsWith(id + "@")) gone.add(k); }
        gone.forEach(((ObjectNode) s.get("rounds"))::remove);
        return "Placar de " + c.path("task").asText() + " zerado.";
    }

    static String remove(ObjectNode s, Reach.Who who, String id) {
        for (String a : List.of("meds", "chores", "dates")) {
            ArrayNode arr = (ArrayNode) s.get(a);
            for (int i = 0; i < arr.size(); i++) if (arr.get(i).path("id").asText().equals(id)) {
                if (!visible(who, arr.get(i))) break;
                String what = arr.get(i).path(a.equals("chores") ? "task" : "what").asText();
                arr.remove(i);
                return "Removido: " + what + ".";
            }
        }
        throw new IllegalArgumentException("no item " + id + " of yours (care.list shows the ids)");
    }

    /** Hers: she created it, it is for her, or for one of her spaces. No stamp: all. */
    static boolean visible(Reach.Who who, JsonNode item) {
        List<String> t = new ArrayList<>(List.of(item.path("by").asText(""), item.path("to").asText(""), item.path("escalate").asText("")));
        item.path("people").forEach(p -> t.add(p.asText()));
        return Reach.sees(who, t.toArray(String[]::new));
    }

    // ══ The clock ════════════════════════════════════════════════════════════

    /** Once a minute: doses due and their escalation, chores' turns, dates ahead. */
    static void tick() {
        try {
            synchronized (LOCK) {
                ObjectNode s = load();
                boolean changed = tickMeds(s) | tickChores(s) | tickDates(s) | prune(s);
                if (changed) save(s);
            }
        } catch (Exception e) {
            System.out.println("[FAMILY-CARE] tick: " + e.getMessage());
        }
    }

    static boolean tickMeds(ObjectNode s) {
        ZonedDateTime now = clock.get();
        boolean changed = false;
        for (JsonNode m : s.get("meds")) {
            if (!onDay(m, now.getDayOfWeek())) continue;
            for (JsonNode t : m.path("times")) {
                LocalTime at = LocalTime.parse(t.asText());
                String key = m.path("id").asText() + "@" + now.toLocalDate() + "T" + t.asText();
                if (now.toLocalTime().isBefore(at) || s.get("doses").has(key)) continue;
                ObjectNode dose = ((ObjectNode) s.get("doses")).putObject(key);
                changed = true;
                if (Duration.between(at, now.toLocalTime()).toMinutes() > 120) { dose.put("missed", true); continue; }   // Kiwi was off
                String ack = Reach.newId("c", ids(s));
                dose.put("ack", ack).put("sent", now.toLocalTime().format(HM));
                notify("💊", t.asText() + " — " + m.path("what").asText() + ". Toque em 👍 Visto quando tomar.", m.path("to").asText(null), ack);
            }
        }
        for (var e : iterable(s.get("doses").fields())) {
            ObjectNode dose = (ObjectNode) e.getValue();
            if (dose.has("taken") || dose.has("missed") || dose.path("escalated").asBoolean(false) || !dose.has("sent")) continue;
            ObjectNode med = find(s, "meds", e.getKey().substring(0, e.getKey().indexOf('@')));
            if (med == null || med.path("escalate").asText("").isBlank()) continue;
            LocalDateTime sent = LocalDateTime.parse(e.getKey().substring(e.getKey().indexOf('@') + 1));
            if (Duration.between(sent, now.toLocalDateTime()).toMinutes() < med.path("after").asInt(DEFAULT_AFTER)) continue;
            dose.put("escalated", true);
            changed = true;
            notify("⚠️", med.path("what").asText() + " das " + sent.toLocalTime().format(HM) + " não foi confirmado ("
                    + med.path("after").asInt(DEFAULT_AFTER) + " min).", med.path("escalate").asText(), null);
        }
        return changed;
    }

    static boolean tickChores(ObjectNode s) {
        ZonedDateTime now = clock.get();
        boolean changed = false;
        for (JsonNode c : s.get("chores")) {
            String key = c.path("id").asText() + "@" + now.toLocalDate();
            if (!due(c.path("every").asText(), now.getDayOfWeek()) || s.get("rounds").has(key)
                    || now.toLocalTime().isBefore(LocalTime.parse(c.path("time").asText("09:00")))) continue;
            List<String> people = new ArrayList<>();
            c.path("people").forEach(p -> people.add(p.asText()));
            int turn = c.path("turn").asInt(0);
            String who = people.get(Math.floorMod(turn, people.size()));
            ((ObjectNode) c).put("turn", turn + 1);
            String ack = Reach.newId("c", ids(s));
            ((ObjectNode) s.get("rounds")).putObject(key).put("who", who).put("ack", ack).put("done", false);
            changed = true;
            notify("🧹", "Hoje é a sua vez: " + c.path("task").asText() + ". Toque em 👍 Visto quando fizer.", who.isEmpty() ? null : who, ack);
        }
        return changed;
    }

    static boolean tickDates(ObjectNode s) {
        ZonedDateTime now = clock.get();
        if (now.toLocalTime().isBefore(LocalTime.parse(dateHour))) return false;
        boolean changed = false;
        LocalDate today = now.toLocalDate();
        for (JsonNode x : s.get("dates")) {
            LocalDate next = nextOf(x.path("when").asText(), today);
            long left = Duration.between(today.atStartOfDay(), next.atStartOfDay()).toDays();
            for (JsonNode b : x.path("before")) {
                if (b.asInt() != left) continue;
                String key = x.path("id").asText() + "@" + next + "@" + left;
                if (s.get("told").has(key)) continue;
                ((ObjectNode) s.get("told")).put(key, today.toString());
                changed = true;
                String what = x.path("what").asText() + age(x.path("when").asText(), next);
                notify("🎂", left == 0 ? "Hoje: " + what + "!" : left == 1 ? "Amanhã: " + what + "." : "Faltam " + left + " dias: " + what + " (" + next.format(DM) + ").",
                        x.path("to").asText(null), null);
            }
        }
        return changed;
    }

    /** Forgets occurrences older than KEEP_DAYS. */
    static boolean prune(ObjectNode s) {
        String cutoff = clock.get().toLocalDate().minusDays(KEEP_DAYS).toString();
        boolean changed = false;
        for (String o : List.of("doses", "rounds")) {
            List<String> old = new ArrayList<>();
            s.get(o).fieldNames().forEachRemaining(k -> { if (k.substring(k.indexOf('@') + 1, k.indexOf('@') + 11).compareTo(cutoff) < 0) old.add(k); });
            old.forEach(((ObjectNode) s.get(o))::remove);
            changed |= !old.isEmpty();
        }
        return changed;
    }

    // ══ Small parts ══════════════════════════════════════════════════════════

    static List<String> times(JsonNode n) {
        List<String> out = new ArrayList<>();
        for (JsonNode t : n) {
            String v = t.asText("").strip();
            if (!v.matches("\\d{1,2}:\\d{2}")) throw new IllegalArgumentException("a time is HH:MM: " + v);
            if (v.length() == 4) v = "0" + v;
            LocalTime.parse(v);
            if (!out.contains(v)) out.add(v);
        }
        Collections.sort(out);
        return out;
    }

    static List<String> days(JsonNode n) {
        List<String> out = new ArrayList<>();
        for (JsonNode d : n) {
            String v = Reach.fold(d.asText()).replace("sábado", "sab");
            v = v.length() >= 3 ? v.substring(0, 3) : v;
            if (!DAYS.contains(v)) throw new IllegalArgumentException("days are seg, ter, qua, qui, sex, sab, dom");
            if (!out.contains(v)) out.add(v);
        }
        return out;
    }

    static boolean onDay(JsonNode m, DayOfWeek d) {
        if (m.path("days").isEmpty()) return true;
        for (JsonNode x : m.path("days")) if (x.asText().equals(DAYS.get(d.getValue() - 1))) return true;
        return false;
    }

    static String daysText(ObjectNode m) {
        if (m.path("days").isEmpty()) return "";
        List<String> d = new ArrayList<>();
        m.path("days").forEach(x -> d.add(x.asText()));
        return " (" + String.join(", ", d) + ")";
    }

    static String every(String raw) {
        String v = Reach.fold(raw).replace(" ", "-");
        if (v.equals("diario") || v.equals("daily") || v.equals("todo-dia")) return "diario";
        if (v.equals("dias-uteis") || v.equals("weekdays")) return "dias-uteis";
        if (v.startsWith("semanal:") && DAYS.contains(v.substring(8, Math.min(v.length(), 11)))) return "semanal:" + v.substring(8, 11);
        throw new IllegalArgumentException("every is diario, dias-uteis or semanal:<seg|ter|qua|qui|sex|sab|dom>");
    }

    static boolean due(String every, DayOfWeek d) {
        return switch (every.contains(":") ? "semanal" : every) {
            case "diario" -> true;
            case "dias-uteis" -> d.getValue() <= 5;
            default -> every.substring(8).equals(DAYS.get(d.getValue() - 1));
        };
    }

    static String everyText(String every) {
        return switch (every.contains(":") ? "semanal" : every) {
            case "diario" -> "todo dia";
            case "dias-uteis" -> "dias úteis";
            default -> "toda " + every.substring(8);
        };
    }

    static LocalDate nextOf(String when, LocalDate from) {
        MonthDay md = MonthDay.parse("--" + when.substring(when.length() - 5));
        LocalDate d = md.atYear(from.getYear());
        return d.isBefore(from) ? md.atYear(from.getYear() + 1) : d;
    }

    static String age(String when, LocalDate on) {
        if (when.length() != 10) return "";
        int years = on.getYear() - Integer.parseInt(when.substring(0, 4));
        return years > 0 ? " (" + years + " anos)" : "";
    }

    static ObjectNode find(ObjectNode s, String arr, String id) {
        for (JsonNode i : s.get(arr)) if (i.path("id").asText().equals(id)) return (ObjectNode) i;
        return null;
    }

    static void put(ObjectNode n, String f, String v) { if (v == null) n.putNull(f); else n.put(f, v); }

    static <T> Iterable<T> iterable(Iterator<T> it) { return () -> it; }

    // ══ Bus ══════════════════════════════════════════════════════════════════

    static void notify(String icon, String text, String to, String ack) {
        OutputStream out = bus;
        if (out == null) return;
        Map<String, Object> n = new LinkedHashMap<>(Map.of("text", text, "icon", icon));
        if (to != null && !to.isBlank()) n.put("to", to);
        if (ack != null) n.put("ack", ack);
        PluginBase.publishSafe(KernelEvent.of("owner.notify", KernelEvent.MAPPER.valueToTree(n).toString(), SOURCE), out);
    }

    static final String PREFIX = "capability.";

    static void handle(String json, OutputStream out) throws Exception {
        bus = out;
        KernelEvent event = KernelEvent.MAPPER.readValue(json, KernelEvent.class);
        if (event.type().equals("notice.ack")) {
            ack(KernelEvent.MAPPER.readTree(event.payload()).path("id").asText(""));
            return;
        }
        if (!event.type().startsWith(PREFIX + "care.")) return;
        String type, body;
        try {
            Object r = run(event.type().substring(PREFIX.length()), KernelEvent.MAPPER.readTree(event.payload()), event.sessionId());
            type = "capability.result";
            body = KernelEvent.MAPPER.writeValueAsString(Map.of("result", r));
        } catch (Exception e) {
            type = "capability.error";
            body = KernelEvent.MAPPER.writeValueAsString(Map.of("reason", "family-care: " + e.getMessage()));
        }
        PluginBase.publishSafe(KernelEvent.withCorrelation(type, body, SOURCE, event.correlationId(), event.sessionId()), out);
    }

    static final AtomicBoolean started = new AtomicBoolean();
    static final ScheduledExecutorService TIMER = Executors.newSingleThreadScheduledExecutor(Thread.ofVirtual().factory());

    public static void main(String[] args) throws Exception {
        KernelEvent.initLogging();
        JsonNode cfg = PluginConfig.load("plugin.json").raw().path("config");
        dateHour = cfg.path("dateHour").asText("09:00");
        PluginBase.run("plugin.json", KernelEvent.DEFAULT_SOCKET, CarePlugin::handle, out -> {
            bus = out;
            if (started.compareAndSet(false, true)) TIMER.scheduleWithFixedDelay(CarePlugin::tick, 20, 60, TimeUnit.SECONDS);
        });
    }
}
