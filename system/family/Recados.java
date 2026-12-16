// Shared helper of the family plugin (no JBang header): the recados, data/family/recados.json.
//
// A recado (space.notify) is kept until it is seen: who sent it, to whom, the text, when, when it
// was seen and whether she was already reminded. At most MAX are kept; seen ones go after 30 days.

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;

final class Recados {

    static final int MAX = 300;
    /** An unseen recado is brought up again, once, when she next talks to Kiwi after this long. */
    static final Duration REMIND_AFTER = Duration.ofHours(1);
    static final Duration KEEP_SEEN = Duration.ofDays(30);

    private Recados() {}

    static Path fileNextTo(Path registry) { return registry.resolveSibling("recados.json"); }

    static ArrayNode read(Path f) throws Exception {
        if (!Files.exists(f)) return KernelEvent.MAPPER.createArrayNode();
        JsonNode n = KernelEvent.MAPPER.readTree(f.toFile());
        return n != null && n.isArray() ? (ArrayNode) n : KernelEvent.MAPPER.createArrayNode();
    }

    static void store(Path f, ArrayNode all, Instant now) throws Exception {
        ArrayNode kept = KernelEvent.MAPPER.createArrayNode();
        for (JsonNode r : all)
            if (!r.hasNonNull("seen") || Instant.parse(r.path("seen").asText()).isAfter(now.minus(KEEP_SEEN))) kept.add(r);
        while (kept.size() > MAX) kept.remove(0);
        Workspace.writeAtomic(f, KernelEvent.MAPPER.writerWithDefaultPrettyPrinter().writeValueAsString(kept));
    }

    /** Keeps a new recado; its id (6 letters and digits) is what "Visto" answers with. */
    static String add(Path f, String from, String fromName, String to, String text, Instant now) throws Exception {
        ArrayNode all = read(f);
        String id;
        do id = Long.toString(Math.floorMod(java.util.concurrent.ThreadLocalRandom.current().nextLong(), 2_176_782_336L), 36);
        while (find(all, id) != null);
        ObjectNode r = all.addObject().put("id", id).put("from", from == null ? "" : from).put("fromName", fromName)
                .put("to", to).put("text", text).put("at", now.toString()).put("reminded", false);
        r.putNull("seen");
        store(f, all, now);
        return id;
    }

    static ObjectNode find(ArrayNode all, String id) {
        for (JsonNode r : all) if (r.path("id").asText().equals(id)) return (ObjectNode) r;
        return null;
    }

    /** She ({@code person}) saw recado {@code id}: the recado, the first time; null otherwise (not hers, unknown, already seen). */
    static ObjectNode ack(Path f, String id, String person, Instant now) throws Exception {
        ArrayNode all = read(f);
        ObjectNode r = find(all, id == null ? "" : id.strip().toLowerCase(java.util.Locale.ROOT));
        if (r == null || !r.path("to").asText().equals(person) || r.hasNonNull("seen")) return null;
        r.put("seen", now.toString());
        store(f, all, now);
        return r;
    }

    /** Her unseen recados older than REMIND_AFTER not yet brought up: marked as reminded and returned. */
    static List<ObjectNode> due(Path f, String person, Instant now) throws Exception {
        ArrayNode all = read(f);
        List<ObjectNode> l = new ArrayList<>();
        for (JsonNode r : all)
            if (r.path("to").asText().equals(person) && !r.hasNonNull("seen") && !r.path("reminded").asBoolean(false)
                    && Instant.parse(r.path("at").asText()).isBefore(now.minus(REMIND_AFTER))) l.add((ObjectNode) r);
        if (l.isEmpty()) return l;
        l.forEach(r -> r.put("reminded", true));
        store(f, all, now);
        return l;
    }

    /** Her latest recados (to her or from her), newest first. */
    static List<JsonNode> of(Path f, String person, int n) throws Exception {
        List<JsonNode> l = new ArrayList<>();
        ArrayNode all = read(f);
        for (int i = all.size() - 1; i >= 0 && l.size() < n; i--) {
            JsonNode r = all.get(i);
            if (r.path("to").asText().equals(person) || r.path("from").asText().equals(person)) l.add(r);
        }
        return l;
    }
}
