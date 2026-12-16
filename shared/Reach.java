// Shared by family-care and family-decide (the same file in each; //SOURCES Reach.java). No JBang header.
//SOURCES KernelClient.java

import com.fasterxml.jackson.databind.JsonNode;
import java.text.Normalizer;
import java.util.*;
import java.util.function.BiFunction;

/**
 * Reach — who asks, and whom she may reach, from generic contracts only (docs/kiwi/family-f6-plano.md):
 *   - the kernel's "principal" stamp (F2) on the request: {id, name, areas, shared?}; none = the
 *     owner using Kiwi alone, as before;
 *   - person.list (F1), asked in her conversation: the people she may reach (an admin: everyone; a
 *     member: who shares a space with her) and the spaces;
 *   - owner.notify {to}: a person's id or a space reaches the private conversations of its members;
 *     no "to" reaches the owner.
 * This class never learns what a family is; without a stamp there is nobody but the owner.
 */
final class Reach {

    /** Who asks. stamped false: no access policy (the owner alone); id "" then. */
    record Who(boolean stamped, String id, String name, List<String> areas, boolean shared) {
        static final Who OWNER = new Who(false, "", "", List.of(), false);
        /** The notice target that is hers: her id (no stamp: null, the owner). */
        String self() { return stamped ? id : null; }
    }

    /** The people she reaches (id → name) and the spaces (id → member ids), as person.list told it. */
    record Directory(Map<String, String> people, Map<String, List<String>> spaces) {
        static final Directory NONE = new Directory(Map.of(), Map.of());
    }

    private Reach() {}

    static Who who(JsonNode payload) {
        JsonNode p = payload == null ? null : payload.get("principal");
        if (p == null || !p.isObject()) return Who.OWNER;
        List<String> areas = new ArrayList<>();
        p.path("areas").forEach(a -> areas.add(a.asText()));
        String id = p.path("id").asText("");
        if (id.isBlank()) throw new IllegalStateException("this conversation belongs to nobody in the house");
        return new Who(true, id, p.path("name").asText(id), List.copyOf(areas), p.path("shared").asBoolean(false));
    }

    /** person.list in the conversation {@code session}; swappable in the tests. */
    static volatile BiFunction<String, Object, JsonNode> personList = (session, unused) -> {
        try {
            KernelClient.Reply r = KernelClient.invoke("person.list", Map.of(), 10_000, session);
            if (r == null || !r.ok()) return null;
            JsonNode res = KernelEvent.MAPPER.readTree(r.payload()).path("result");
            return res.isTextual() ? KernelEvent.MAPPER.readTree(res.asText()) : res;
        } catch (Exception e) { return null; }
    };

    /** Whom {@code who} reaches; asked only when there is a stamp (without one there is only the owner). */
    static Directory directory(Who who, String session) {
        if (!who.stamped()) return Directory.NONE;
        JsonNode list = personList.apply(session, null);
        if (list == null) throw new IllegalStateException("the house's people are not available right now (person.list)");
        Map<String, String> people = new LinkedHashMap<>();
        list.path("people").forEach(p -> people.put(p.path("id").asText(), p.path("name").asText()));
        Map<String, List<String>> spaces = new LinkedHashMap<>();
        list.path("spaces").fields().forEachRemaining(e -> {
            List<String> m = new ArrayList<>();
            e.getValue().forEach(x -> m.add(x.asText()));
            spaces.put(e.getKey(), List.copyOf(m));
        });
        return new Directory(people, spaces);
    }

    /**
     * A notice target {@code ref} (a person's id or name, or a space) that {@code who} may reach,
     * as its id; blank = herself. A space must be one of hers; a person must be in her directory.
     */
    static String target(Who who, Directory d, String ref) {
        String r = ref == null ? "" : ref.strip();
        if (r.isEmpty() || r.equalsIgnoreCase("eu") || r.equalsIgnoreCase("me")) return who.self();
        if (!who.stamped())
            throw new IllegalArgumentException("only you use this Kiwi: notices go to you (leave 'to' empty)");
        if (r.equals(who.id())) return who.id();
        if (who.areas().contains(r) && d.spaces().containsKey(r)) return r;
        if (d.people().containsKey(r)) return r;
        List<String> byName = new ArrayList<>();
        d.people().forEach((id, name) -> { if (fold(name).equals(fold(r)) || fold(name).startsWith(fold(r) + " ")) byName.add(id); });
        if (byName.size() == 1) return byName.get(0);
        if (byName.size() > 1) throw new IllegalArgumentException("several people match " + r + ": say which (person.list)");
        if (d.spaces().containsKey(fold(r)) && who.areas().contains(fold(r))) return fold(r);
        throw new IllegalArgumentException("you cannot reach " + r + ": only yourself, the people you share a space with, or your spaces");
    }

    /** The people of a target: a space's members, or the person alone. */
    static List<String> members(Directory d, String target) {
        if (target == null) return List.of();
        List<String> m = d.spaces().get(target);
        return m != null ? m : List.of(target);
    }

    static String name(Directory d, String id) {
        if (id == null) return "você";
        return d.people().getOrDefault(id, id);
    }

    /** True when {@code target} (a notice's "to") is hers to see: herself, or one of her areas. No stamp: all. */
    static boolean sees(Who who, String... targets) {
        if (!who.stamped()) return true;
        for (String t : targets) if (t != null && (t.equals(who.id()) || who.areas().contains(t))) return true;
        return false;
    }

    static String fold(String s) {
        return Normalizer.normalize(s == null ? "" : s, Normalizer.Form.NFD).replaceAll("\\p{M}", "").toLowerCase(Locale.ROOT).strip();
    }

    /** A notice id: a dash keeps it apart from any recado id (letters and digits only). */
    static String newId(String prefix, Set<String> taken) {
        String id;
        do id = prefix + "-" + Long.toString(Math.floorMod(java.util.concurrent.ThreadLocalRandom.current().nextLong(), 60_466_176L), 36);
        while (taken.contains(id));
        return id;
    }
}
