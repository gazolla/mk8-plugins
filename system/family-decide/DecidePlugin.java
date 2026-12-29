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
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.*;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.Supplier;

/**
 * DecidePlugin (family-decide) — deciding together (docs/kiwi/family-f6-plano.md §4).
 *
 *   decide.santa.draw  {name, space? | people?[], exclude?[], budget?, date?}  secret santa: each one
 *                      gets only her own match, in private; no capability ever shows the whole draw
 *   decide.santa.mine  {name?}                  "quem eu tirei?" — hers only
 *   decide.poll.create {question, options?[], mode, space? | people?[], closes?}
 *                      privada: each one asked in private, answers secret; rapida: told to the space
 *   decide.answer      {poll?, answer}          one answer per person, changeable while open
 *   decide.result      {poll}                   counts, who has not answered (names only), open answers shuffled
 *   decide.close       {poll}                   only who created it
 *   decide.list        {}                       her open polls and her draws
 *
 * Who asks: the kernel's "principal" stamp; the participants: person.list in her conversation
 * (Reach.java). Without people (Kiwi alone) it says it needs them. The summary of a poll is the
 * assistant's, from decide.result — this plugin never calls a model. State: data/family-decide.json.
 */
public class DecidePlugin {

    static final String SOURCE = "family-decide";
    static final int PRIVATE_MINUTES = 24 * 60, QUICK_MINUTES = 60, MAX_PEOPLE = 40;

    static volatile Path file = Workspace.PROJECT_ROOT.resolve("data").resolve("family-decide.json");
    static volatile Supplier<Instant> clock = Instant::now;
    static volatile Random random = new Random();
    static volatile OutputStream bus;
    static final Object LOCK = new Object();

    // ══ Store ════════════════════════════════════════════════════════════════

    static ObjectNode load() throws Exception {
        ObjectNode s = Files.isRegularFile(file) ? (ObjectNode) KernelEvent.MAPPER.readTree(Files.readString(file))
                                                 : KernelEvent.MAPPER.createObjectNode();
        for (String a : List.of("draws", "polls")) if (!s.path(a).isArray()) s.putArray(a);
        return s;
    }

    static void save(ObjectNode s) throws Exception {
        Files.createDirectories(file.getParent());
        Workspace.writeAtomic(file, KernelEvent.MAPPER.writerWithDefaultPrettyPrinter().writeValueAsString(s));
    }

    static Set<String> ids(ObjectNode s) {
        Set<String> t = new HashSet<>();
        for (String a : List.of("draws", "polls")) s.path(a).forEach(i -> t.add(i.path("id").asText()));
        return t;
    }

    // ══ Capabilities ═════════════════════════════════════════════════════════

    static Object run(String cap, JsonNode payload, String session) throws Exception {
        JsonNode in = payload.has("input") ? payload.path("input") : payload;
        Reach.Who who = Reach.who(payload);
        if (!who.stamped())
            throw new IllegalArgumentException("deciding together needs the house's people (the family plugin): only you use this Kiwi");
        synchronized (LOCK) {
            ObjectNode s = load();
            Object r = switch (cap) {
                case "decide.santa.draw"  -> draw(s, who, Reach.directory(who, session), in);
                case "decide.santa.mine"  -> mine(s, who, Reach.directory(who, session), in.path("name").asText(""));
                case "decide.poll.create" -> create(s, who, Reach.directory(who, session), in);
                case "decide.answer"      -> answer(s, who, Reach.directory(who, session), in.path("poll").asText(""), in.path("answer").asText(""));
                case "decide.result"      -> result(s, who, Reach.directory(who, session), poll(s, who, in.path("poll").asText("")));
                case "decide.close"       -> close(s, who, Reach.directory(who, session), in.path("poll").asText(""));
                case "decide.list"        -> list(s, who);
                default -> throw new IllegalArgumentException("unknown capability " + cap);
            };
            save(s);
            return r;
        }
    }

    /** The people taking part: a space's members (hers) or people she reaches; she counts when she is in the space. */
    static List<String> participants(Reach.Who who, Reach.Directory d, JsonNode in) {
        List<String> out = new ArrayList<>();
        String space = in.path("space").asText("").strip();
        if (!space.isEmpty()) {
            String t = Reach.target(who, d, space);
            if (!d.spaces().containsKey(t)) throw new IllegalArgumentException(space + " is not one of your spaces");
            out.addAll(Reach.members(d, t));
        }
        for (JsonNode p : in.path("people")) {
            String t = Reach.target(who, d, p.asText());
            if (d.spaces().containsKey(t)) throw new IllegalArgumentException(p.asText() + " is a space: use 'space'");
            if (!out.contains(t)) out.add(t);
        }
        if (out.isEmpty()) throw new IllegalArgumentException("say who takes part: a space (familia) or people");
        if (out.size() > MAX_PEOPLE) throw new IllegalArgumentException("at most " + MAX_PEOPLE + " people");
        return out;
    }

    // ── Secret santa ──

    static String draw(ObjectNode s, Reach.Who who, Reach.Directory d, JsonNode in) {
        String name = in.path("name").asText("").strip();
        if (name.isEmpty()) name = "Amigo secreto " + java.time.Year.now();
        List<String> people = participants(who, d, in);
        if (people.size() < 3) throw new IllegalArgumentException("a secret santa needs at least 3 people");
        Set<String> excluded = new HashSet<>();
        for (JsonNode x : in.path("exclude")) {
            String[] pair = x.asText().split("[+,&/]| e ");
            if (pair.length != 2) throw new IllegalArgumentException("exclude pairs as 'ana+pedro': " + x.asText());
            String a = Reach.target(who, d, pair[0]), b = Reach.target(who, d, pair[1]);
            excluded.add(a + ">" + b);
            excluded.add(b + ">" + a);
        }
        Map<String, String> pairs = derange(people, excluded);
        if (pairs == null) throw new IllegalArgumentException("no draw fits those exclusions: remove one");
        ObjectNode x = ((ArrayNode) s.get("draws")).addObject().put("id", Reach.newId("s", ids(s))).put("name", name)
                .put("by", who.id()).put("at", clock.get().toString())
                .put("budget", in.path("budget").asText("")).put("date", in.path("date").asText(""));
        ObjectNode p = x.putObject("pairs");
        pairs.forEach(p::put);
        ObjectNode names = x.putObject("names");                                 // as the organizer reached them: Ana may not reach Pedro
        people.forEach(id -> names.put(id, Reach.name(d, id)));
        String extra = (x.path("budget").asText().isBlank() ? "" : " Valor: " + x.path("budget").asText() + ".")
                + (x.path("date").asText().isBlank() ? "" : " Data: " + x.path("date").asText() + ".");
        for (var e : pairs.entrySet())
            notify("🎁", name + ": você tirou **" + Reach.name(d, e.getValue()) + "**. Só você sabe — guarde segredo." + extra, e.getKey());
        return "🎁 " + name + ": sorteio feito para " + people.size() + " pessoas; cada uma recebeu o seu no privado. "
                + "Ninguém mais sabe quem tirou quem — nem quem organizou (id " + x.path("id").asText() + ").";
    }

    /** A random assignment with nobody drawing herself or an excluded pair; null when none is found. */
    static Map<String, String> derange(List<String> people, Set<String> excluded) {
        for (int attempt = 0; attempt < 2000; attempt++) {
            List<String> to = new ArrayList<>(people);
            Collections.shuffle(to, random);
            boolean ok = true;
            for (int i = 0; i < people.size() && ok; i++)
                ok = !people.get(i).equals(to.get(i)) && !excluded.contains(people.get(i) + ">" + to.get(i));
            if (!ok) continue;
            Map<String, String> m = new LinkedHashMap<>();
            for (int i = 0; i < people.size(); i++) m.put(people.get(i), to.get(i));
            return m;
        }
        return null;
    }

    static String mine(ObjectNode s, Reach.Who who, Reach.Directory d, String name) {
        ArrayNode draws = (ArrayNode) s.get("draws");
        for (int i = draws.size() - 1; i >= 0; i--) {
            JsonNode x = draws.get(i);
            if (!name.isBlank() && !Reach.fold(x.path("name").asText()).contains(Reach.fold(name))) continue;
            if (!x.path("pairs").has(who.id())) continue;
            if (who.shared()) throw new IllegalArgumentException("ask in a private conversation: it is a secret");
            String drew = x.path("pairs").path(who.id()).asText();
            return x.path("name").asText() + ": você tirou " + x.path("names").path(drew).asText(Reach.name(d, drew)) + ".";
        }
        throw new IllegalArgumentException("you are in no secret santa" + (name.isBlank() ? "" : " called " + name));
    }

    // ── Polls ──

    static String create(ObjectNode s, Reach.Who who, Reach.Directory d, JsonNode in) {
        String question = in.path("question").asText("").strip();
        if (question.isEmpty()) throw new IllegalArgumentException("question is required");
        String mode = Reach.fold(in.path("mode").asText("privada"));
        if (mode.startsWith("priv")) mode = "privada";
        else if (mode.startsWith("rap") || mode.startsWith("quick")) mode = "rapida";
        else throw new IllegalArgumentException("mode is privada or rapida");
        List<String> options = new ArrayList<>();
        for (JsonNode o : in.path("options")) if (!o.asText().isBlank() && !options.contains(o.asText().strip())) options.add(o.asText().strip());
        if (options.size() == 1) throw new IllegalArgumentException("give two options or more (or none, for an open answer)");
        List<String> people = participants(who, d, in);
        String space = in.path("space").asText("").isBlank() ? null : Reach.target(who, d, in.path("space").asText());
        int minutes = in.path("closes").asInt(mode.equals("privada") ? PRIVATE_MINUTES : QUICK_MINUTES);
        if (minutes < 5 || minutes > 14 * 24 * 60) throw new IllegalArgumentException("closes is 5 minutes to 14 days");
        ObjectNode p = ((ArrayNode) s.get("polls")).addObject().put("id", Reach.newId("v", ids(s))).put("question", question)
                .put("mode", mode).put("by", who.id()).put("closes", clock.get().plus(minutes, ChronoUnit.MINUTES).toString())
                .put("closed", false);
        if (space == null) p.putNull("space"); else p.put("space", space);
        options.forEach(p.putArray("options")::add);
        people.forEach(p.putArray("people")::add);
        ObjectNode names = p.putObject("names");
        people.forEach(id -> names.put(id, Reach.name(d, id)));
        p.putObject("answers");
        String how = options.isEmpty() ? "Responda com suas palavras." : "Opções: " + numbered(options) + ".";
        String id = p.path("id").asText();
        if (mode.equals("privada"))
            for (String person : people)
                notify("🗳️", Reach.name(d, who.id()) + " pergunta (enquete privada — sua resposta é secreta): " + question + " " + how
                        + " Responda aqui, citando a enquete " + id + ".", person);
        else
            notify("🗳️", "Votação rápida de " + Reach.name(d, who.id()) + ": " + question + " " + how + " Vote falando comigo (enquete " + id + ").",
                    space != null ? space : String.join(",", people));
        return "🗳️ Enquete " + id + " (" + mode + ") enviada a " + people.size() + " pessoas; fecha em "
                + (minutes >= 120 ? minutes / 60 + " h" : minutes + " min") + " ou quando todos responderem.";
    }

    static String answer(ObjectNode s, Reach.Who who, Reach.Directory d, String pollId, String raw) {
        if (raw.isBlank()) throw new IllegalArgumentException("answer is required");
        ObjectNode p = pollId.isBlank() ? onlyOpen(s, who) : poll(s, who, pollId);
        if (p.path("closed").asBoolean(false)) throw new IllegalArgumentException("poll " + p.path("id").asText() + " is closed");
        if (!contains(p.path("people"), who.id())) throw new IllegalArgumentException("you are not in poll " + p.path("id").asText());
        if (p.path("mode").asText().equals("privada") && who.shared())
            throw new IllegalArgumentException("this poll is private: answer in your private conversation");
        String value = raw.strip();
        List<String> options = new ArrayList<>();
        p.path("options").forEach(o -> options.add(o.asText()));
        if (!options.isEmpty()) value = option(options, value);
        boolean changed = p.path("answers").has(who.id());
        ((ObjectNode) p.get("answers")).put(who.id(), value);
        String r = (changed ? "Resposta trocada" : "Resposta registrada") + " na enquete " + p.path("id").asText() + ".";
        if (p.path("answers").size() >= p.path("people").size()) r += " " + closeAndTell(p, d);
        return r;
    }

    static String option(List<String> options, String v) {
        if (v.matches("\\d+")) {
            int n = Integer.parseInt(v);
            if (n >= 1 && n <= options.size()) return options.get(n - 1);
        }
        for (String o : options) if (Reach.fold(o).equals(Reach.fold(v))) return o;
        List<String> partial = options.stream().filter(o -> Reach.fold(o).contains(Reach.fold(v)) || Reach.fold(v).contains(Reach.fold(o))).toList();
        if (partial.size() == 1) return partial.get(0);
        throw new IllegalArgumentException("the options are " + numbered(options) + ": answer one of them");
    }

    /** Counts, who has not answered (names only), open answers shuffled — never who answered what. */
    static String result(ObjectNode s, Reach.Who who, Reach.Directory d, ObjectNode p) {
        StringBuilder sb = new StringBuilder("🗳️ " + p.path("question").asText() + (p.path("closed").asBoolean() ? " (encerrada)" : " (aberta)") + "\n");
        List<String> options = new ArrayList<>();
        p.path("options").forEach(o -> options.add(o.asText()));
        List<String> given = new ArrayList<>();
        p.path("answers").forEach(a -> given.add(a.asText()));
        if (!options.isEmpty()) {
            for (String o : options) sb.append("- ").append(o).append(": ").append(given.stream().filter(o::equals).count()).append('\n');
        } else {
            List<String> shuffled = new ArrayList<>(given);
            Collections.shuffle(shuffled, random);
            shuffled.forEach(a -> sb.append("- \"").append(a).append("\"\n"));
        }
        List<String> missing = new ArrayList<>();
        p.path("people").forEach(x -> { if (!p.path("answers").has(x.asText())) missing.add(p.path("names").path(x.asText()).asText(Reach.name(d, x.asText()))); });
        sb.append(given.size()).append(" de ").append(p.path("people").size()).append(" responderam");
        if (!missing.isEmpty() && !p.path("closed").asBoolean()) sb.append("; faltam: ").append(String.join(", ", missing));
        return sb.append('.').toString();
    }

    static String close(ObjectNode s, Reach.Who who, Reach.Directory d, String pollId) {
        ObjectNode p = poll(s, who, pollId);
        if (!p.path("by").asText().equals(who.id())) throw new IllegalArgumentException("only who created the poll closes it");
        if (p.path("closed").asBoolean(false)) return "Já estava encerrada.\n" + result(s, who, d, p);
        return closeAndTell(p, d);
    }

    /** Closes the poll and tells its space (or its people) the result. */
    static String closeAndTell(ObjectNode p, Reach.Directory d) {
        p.put("closed", true);
        String text = result(null, null, d, p);
        List<String> to = new ArrayList<>();
        if (!p.path("space").isNull() && !p.path("space").asText().isBlank()) to.add(p.path("space").asText());
        else p.path("people").forEach(x -> to.add(x.asText()));
        if (!to.contains(p.path("by").asText()) && (p.path("space").isNull() || p.path("space").asText().isBlank())) to.add(p.path("by").asText());
        notify("🗳️", "Resultado — " + text.substring(text.indexOf(' ') + 1), String.join(",", to));
        return "Encerrada; o resultado foi enviado.";
    }

    static String list(ObjectNode s, Reach.Who who) {
        StringBuilder sb = new StringBuilder();
        for (JsonNode p : s.get("polls"))
            if (!p.path("closed").asBoolean() && (contains(p.path("people"), who.id()) || p.path("by").asText().equals(who.id())))
                sb.append("🗳️ ").append(p.path("id").asText()).append(" ").append(p.path("question").asText())
                  .append(p.path("answers").has(who.id()) ? " (você respondeu)" : contains(p.path("people"), who.id()) ? " (falta você)" : "").append('\n');
        for (JsonNode x : s.get("draws"))
            if (x.path("pairs").has(who.id()) || x.path("by").asText().equals(who.id()))
                sb.append("🎁 ").append(x.path("id").asText()).append(" ").append(x.path("name").asText()).append('\n');
        return sb.isEmpty() ? "Nenhuma enquete aberta nem amigo secreto." : sb.toString().strip();
    }

    static ObjectNode poll(ObjectNode s, Reach.Who who, String id) {
        for (JsonNode p : s.get("polls"))
            if (p.path("id").asText().equals(id) && (contains(p.path("people"), who.id()) || p.path("by").asText().equals(who.id())))
                return (ObjectNode) p;
        throw new IllegalArgumentException("no poll " + id + " of yours (decide.list shows them)");
    }

    static ObjectNode onlyOpen(ObjectNode s, Reach.Who who) {
        List<ObjectNode> open = new ArrayList<>();
        for (JsonNode p : s.get("polls")) if (!p.path("closed").asBoolean() && contains(p.path("people"), who.id())) open.add((ObjectNode) p);
        if (open.size() == 1) return open.get(0);
        if (open.isEmpty()) throw new IllegalArgumentException("no open poll for you");
        throw new IllegalArgumentException("several open polls: say which (" + open.stream().map(p -> p.path("id").asText()).toList() + ")");
    }

    static String numbered(List<String> options) {
        List<String> n = new ArrayList<>();
        for (int i = 0; i < options.size(); i++) n.add((i + 1) + ") " + options.get(i));
        return String.join("  ", n);
    }

    static boolean contains(JsonNode arr, String v) {
        for (JsonNode x : arr) if (x.asText().equals(v)) return true;
        return false;
    }

    // ══ The clock: polls past their time close and are told ═══════════════════

    static void tick() {
        try {
            synchronized (LOCK) {
                ObjectNode s = load();
                boolean changed = false;
                for (JsonNode p : s.get("polls"))
                    if (!p.path("closed").asBoolean() && !Instant.parse(p.path("closes").asText()).isAfter(clock.get())) {
                        closeAndTell((ObjectNode) p, Reach.Directory.NONE);          // its names were kept at creation
                        changed = true;
                    }
                if (changed) save(s);
            }
        } catch (Exception e) {
            System.out.println("[FAMILY-DECIDE] tick: " + e.getMessage());
        }
    }

    // ══ Bus ══════════════════════════════════════════════════════════════════

    static void notify(String icon, String text, String to) {
        OutputStream out = bus;
        if (out == null) return;
        Map<String, Object> n = new LinkedHashMap<>(Map.of("text", text, "icon", icon));
        if (to != null && !to.isBlank()) n.put("to", to.contains(",") ? Arrays.asList(to.split(",")) : to);
        PluginBase.publishSafe(KernelEvent.of("owner.notify", KernelEvent.MAPPER.valueToTree(n).toString(), SOURCE), out);
    }

    static final String PREFIX = "capability.";

    static void handle(String json, OutputStream out) throws Exception {
        bus = out;
        KernelEvent event = KernelEvent.MAPPER.readValue(json, KernelEvent.class);
        if (!event.type().startsWith(PREFIX + "decide.")) return;
        String type, body;
        try {
            Object r = run(event.type().substring(PREFIX.length()), KernelEvent.MAPPER.readTree(event.payload()), event.sessionId());
            type = "capability.result";
            body = KernelEvent.MAPPER.writeValueAsString(Map.of("result", r));
        } catch (Exception e) {
            type = "capability.error";
            body = KernelEvent.MAPPER.writeValueAsString(Map.of("reason", "family-decide: " + e.getMessage()));
        }
        PluginBase.publishSafe(KernelEvent.withCorrelation(type, body, SOURCE, event.correlationId(), event.sessionId()), out);
    }

    static final AtomicBoolean started = new AtomicBoolean();
    static final ScheduledExecutorService TIMER = Executors.newSingleThreadScheduledExecutor(Thread.ofVirtual().factory());

    public static void main(String[] args) throws Exception {
        KernelEvent.initLogging();
        PluginBase.run("plugin.json", KernelEvent.DEFAULT_SOCKET, DecidePlugin::handle, out -> {
            bus = out;
            if (started.compareAndSet(false, true)) TIMER.scheduleWithFixedDelay(DecidePlugin::tick, 30, 60, TimeUnit.SECONDS);
        });
    }
}
