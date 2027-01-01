// Part of the family plugin (included via //SOURCES). No JBang header (not an entry point).
//
// The household registry: data/family/users.json, read and written only here.
//
//   {"version": 1,
//    "people": [{"id": "dono", "name": "Gazolla", "role": "admin", "primary": true,
//                "accounts": ["telegram:42", "console:local"]},
//               {"id": "ana", "name": "Ana", "role": "membro", "accounts": ["telegram:77"]}],
//    "spaces":   {"familia": ["dono", "ana"]},
//    "channels": {"telegram": "tg", "console": "console"},
//    "revoked":  ["telegram:88"]}
//
// Areas (docs/kiwi/family-f2-plano.md §3): each person's own area is her id; each space is an
// area of its members. "revoked" keeps the accounts of people removed, so their sessions (and
// their routines) are refused by the kernel; an account added again leaves it.
//
// A child (docs/kiwi/family-f7-plano.md §3.1): role "crianca", never admin, with optional
// "guardians" (ids; default the house's admins), "quiet" ("21:00-07:00"), "deny" (capability tags;
// default ["external"]) and "born" (yyyy-MM-dd). Her principal carries deny, quiet, guidance and
// denyNote — generic fields the kernel, the channels and the context apply without knowing why.
//
// "channels" is what each channel said its session prefix is (channel.accounts); a person's
// sessions are <prefix>-<account> ("tg-77", and "tg-77-1a2b3c4d" after /reset). The registry is
// born with one person — the owner, admin and primary — who gets every account the channels allow
// by their own configuration (migration: what was the owner's stays the owner's).

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.*;

final class Household {

    static final String ADMIN = "admin", MEMBER = "member", CHILD = "child", GUEST = "guest", FAMILY = "familia";

    // What a child gets by default (plugin.json "config": childQuiet, childDeny, childGuidance, childTutorGuidance).
    static volatile String childQuiet = "21:00-07:00";
    static volatile List<String> childDeny = List.of("external");
    static volatile String childGuidance = "Você está falando com {nome}, uma criança{idade}. Use linguagem simples e carinhosa, "
            + "adequada à idade; nada de conteúdo adulto, violento ou assustador. Não peça nem guarde dados pessoais "
            + "(endereço, escola, telefone, fotos). Em assunto sério — saúde, medo, alguém que a incomoda — acolha e "
            + "sugira falar com {responsaveis}. Nunca proponha segredos.";
    static volatile String childTutorGuidance = "When helping with schoolwork or homework, act as a patient Socratic tutor adapted to her age: "
            + "ask guiding questions, explain concepts with simple examples, and let her arrive at the final answer instead of solving exercises outright.";
    static volatile int guestDefaultHours = 72;
    static volatile int guestMaxHours = 720;
    static volatile List<String> guestDeny = List.of("external");
    static volatile java.util.function.Supplier<java.time.Instant> clock = java.time.Instant::now;
    /** Optional alias map loaded from plugin.json "config.relationAliases" (e.g. pai -> dad, filho -> son). */
    static volatile Map<String, String> relationAliases = Map.of();
    static final java.util.regex.Pattern QUIET = java.util.regex.Pattern.compile("([01]\\d|2[0-3]):[0-5]\\d-([01]\\d|2[0-3]):[0-5]\\d");
    static final java.util.regex.Pattern TAG = java.util.regex.Pattern.compile("[a-z0-9][a-z0-9-]{0,31}");
    static final java.util.regex.Pattern CONTROL = java.util.regex.Pattern.compile("[\\p{Cntrl}]");

    static boolean child(JsonNode p) {
        if (p == null) return false;
        String r = p.path("role").asText();
        return CHILD.equals(r) || "crianca".equals(r);
    }

    static boolean guest(JsonNode p) {
        if (p == null) return false;
        String r = p.path("role").asText();
        return GUEST.equals(r) || "convidado".equals(r) || "visita".equals(r);
    }

    /** Fail-safe: a guest without a valid future expiresAt is expired. */
    static boolean expired(JsonNode p, java.time.Instant now) {
        if (!guest(p)) return false;
        String exp = p.path("expiresAt").asText("").strip();
        if (exp.isEmpty()) return true;
        try { return !java.time.Instant.parse(exp).isAfter(now); }
        catch (Exception e) { return true; }
    }

    static int guestHours(JsonNode in) {
        int h = in.hasNonNull("expiresHours") ? in.path("expiresHours").asInt(-1) : guestDefaultHours;
        if (h <= 0 || h > guestMaxHours)
            throw new IllegalArgumentException("expiresHours must be between 1 and " + guestMaxHours);
        return h;
    }
    static final java.util.regex.Pattern ACCOUNT = java.util.regex.Pattern.compile("[a-z][a-z0-9-]*:[A-Za-z0-9_.@-]+");

    private Household() {}

    // ── Reading ───────────────────────────────────────────────────────────────

    /** The registry, born (with the owner as admin) the first time it is needed. */
    static ObjectNode read(Path file) throws Exception {
        if (!Files.exists(file)) {
            ObjectNode root = KernelEvent.MAPPER.createObjectNode();
            root.put("version", 1);
            ObjectNode owner = root.putArray("people").addObject();
            owner.put("id", "dono");
            owner.put("name", "Dono");
            owner.put("role", ADMIN);
            owner.put("primary", true);
            owner.putArray("accounts");
            root.putObject("spaces");
            root.putObject("channels");
            store(file, root);
        }
        JsonNode n = KernelEvent.MAPPER.readTree(file.toFile());
        if (!n.isObject() || !n.path("people").isArray()) throw new IllegalStateException(file + " is not a registry");
        ObjectNode root = (ObjectNode) n;
        if (!root.path("spaces").isObject()) root.putObject("spaces");
        if (!root.path("channels").isObject()) root.putObject("channels");
        return root;
    }

    /** "telegram:77" with telegram's prefix "tg" → "tg-77". */
    static List<String> sessions(ObjectNode root, JsonNode person) {
        List<String> l = new ArrayList<>();
        for (JsonNode a : person.path("accounts")) {
            String acc = a.asText();
            int colon = acc.indexOf(':');
            if (colon <= 0) continue;
            String channel = acc.substring(0, colon);
            l.add(root.path("channels").path(channel).asText(channel) + "-" + acc.substring(colon + 1));
        }
        return l;
    }

    /** The person a session belongs to (her own conversations, "/reset" ones too; never a group's): null if nobody. */
    static JsonNode personOfSession(ObjectNode root, String session) {
        if (session == null || session.contains(":")) return null;
        for (JsonNode p : root.path("people"))
            for (String s : sessions(root, p)) if (session.equals(s) || session.startsWith(s + "-")) return p;
        return null;
    }

    static boolean admin(JsonNode p) { return p != null && ADMIN.equals(p.path("role").asText()); }

    static String id(JsonNode p) { return p.path("id").asText(); }

    /** A recado from one person to another: to herself, from an admin, or between people of one space. */
    static boolean canNotify(ObjectNode root, JsonNode from, JsonNode to) {
        if (from == null || to == null) return false;
        if (id(from).equals(id(to)) || admin(from)) return true;
        for (var e : iterable(root.path("spaces").fields()))
            if (contains(e.getValue(), id(from)) && contains(e.getValue(), id(to))) return true;
        return false;
    }

    static List<String> spacesOf(ObjectNode root, String personId) {
        List<String> l = new ArrayList<>();
        for (var e : iterable(root.path("spaces").fields())) if (contains(e.getValue(), personId)) l.add(e.getKey());
        return l;
    }

    // ── The policy (the generic contract the kernel and the channels read) ────

    /**
     * access.policy: admins may call guarded capabilities and get the system's notices; each
     * principal's home is her own area and her areas are it plus her spaces.
     */
    static Map<String, Object> policy(ObjectNode root) { return policy(root, clock.get()); }

    static Map<String, Object> policy(ObjectNode root, java.time.Instant now) {
        List<Map<String, Object>> principals = new ArrayList<>();
        ArrayNode revokedAccounts = KernelEvent.MAPPER.createArrayNode();
        if (root.path("revoked").isArray()) root.path("revoked").forEach(revokedAccounts::add);
        for (JsonNode p : root.path("people")) {
            if (expired(p, now)) {
                p.path("accounts").forEach(revokedAccounts::add);
                continue;
            }
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("id", id(p));
            m.put("name", p.path("name").asText(id(p)));
            m.put("guarded", admin(p));
            m.put("notices", admin(p));
            m.put("primary", p.path("primary").asBoolean(false));
            m.put("accounts", strings(p.path("accounts")));
            m.put("sessions", sessions(root, p));
            m.put("home", id(p));
            List<String> areas = new ArrayList<>(List.of(id(p)));
            areas.addAll(spacesOf(root, id(p)));
            m.put("areas", areas);
            String rel = p.path("relation").asText("");
            if (!rel.isBlank()) m.put("relation", rel);
            if (child(p)) limits(root, p, m);
            if (guest(p)) {
                m.put("deny", p.has("deny") ? strings(p.path("deny")) : guestDeny);
                m.put("expiresAt", p.path("expiresAt").asText(""));
            }
            principals.add(m);
        }
        ObjectNode gone = KernelEvent.MAPPER.createObjectNode();
        gone.set("accounts", revokedAccounts);
        List<Map<String, Object>> groups = new ArrayList<>();             // a group conversation tied to a space
        root.path("groups").fields().forEachRemaining(g -> {
            int colon = g.getKey().indexOf(':');
            if (colon <= 0) return;
            String channel = g.getKey().substring(0, colon);
            groups.add(Map.of("session", root.path("channels").path(channel).asText(channel) + "-" + g.getKey().substring(colon + 1),
                    "area", g.getValue().asText()));
        });
        return Map.of("version", 1, "principals", principals, "unknownSessions", "deny-guarded",
                "revokedSessions", sessions(root, gone), "groups", groups);
    }

    /** A child's principal fields: deny, quiet, guidance, denyNote. */
    static void limits(ObjectNode root, JsonNode p, Map<String, Object> m) {
        m.put("deny", p.has("deny") ? strings(p.path("deny")) : childDeny);
        String quiet = p.path("quiet").asText(childQuiet);
        if (!quiet.isBlank()) m.put("quiet", quiet);
        List<String> names = new ArrayList<>();
        for (String g : guardians(root, p)) names.add(find(root, g).path("name").asText(g));
        String who = names.isEmpty() ? "um adulto da casa" : String.join(" ou ", names);
        String age = "";
        try {
            if (!p.path("born").asText("").isBlank())
                age = " de " + java.time.Period.between(java.time.LocalDate.parse(p.path("born").asText()), java.time.LocalDate.now()).getYears() + " anos";
        } catch (Exception ignored) {}
        String g = childGuidance.replace("{nome}", p.path("name").asText(id(p))).replace("{idade}", age).replace("{responsaveis}", who);
        if (p.path("tutorMode").asBoolean(false) && childTutorGuidance != null && !childTutorGuidance.isBlank())
            g = g + " " + childTutorGuidance;
        m.put("guidance", g);
        m.put("denyNote", "peça para " + who);
    }

    /** Her guardians: the ones named (who still share a space with her), else the house's admins. */
    static List<String> guardians(ObjectNode root, JsonNode p) {
        List<String> out = new ArrayList<>();
        for (String g : strings(p.path("guardians"))) {
            JsonNode q = find(root, g);
            if (q != null && !child(q) && sharesSpace(root, p, q)) out.add(g);
        }
        if (out.isEmpty()) for (JsonNode q : root.path("people")) if (admin(q)) out.add(id(q));
        return out;
    }

    static boolean sharesSpace(ObjectNode root, JsonNode a, JsonNode b) {
        for (var e : iterable(root.path("spaces").fields()))
            if (contains(e.getValue(), id(a)) && contains(e.getValue(), id(b))) return true;
        return false;
    }

    /** person.update's child fields (quiet, deny, guardians, born, tutorMode); "" clears one back to the default. */
    static void childFields(ObjectNode root, ObjectNode p, JsonNode in) {
        boolean any = in.has("quiet") || in.has("deny") || in.has("guardians") || in.has("born") || in.has("tutorMode");
        if (!any) return;
        if (!child(p)) throw new IllegalArgumentException("quiet, deny, guardians, born and tutorMode are for a child (role child)");
        if (in.has("quiet")) {
            String q = in.path("quiet").asText("").strip();
            if (q.isEmpty()) p.remove("quiet");
            else if (q.equals("-")) p.put("quiet", "");
            else if (QUIET.matcher(q).matches()) p.put("quiet", q);
            else throw new IllegalArgumentException("quiet is HH:MM-HH:MM (e.g. 21:00-07:00), '-' for none, or '' for the default");
        }
        if (in.has("deny")) {
            if (!in.path("deny").isArray()) p.remove("deny");
            else {
                ArrayNode d = p.putArray("deny");
                for (JsonNode t : in.path("deny")) {
                    if (!TAG.matcher(t.asText()).matches()) throw new IllegalArgumentException("deny holds capability tags such as external or web");
                    d.add(t.asText());
                }
            }
        }
        if (in.has("guardians")) {
            ArrayNode g = p.putArray("guardians");
            for (JsonNode x : in.path("guardians")) {
                JsonNode q = find(root, x.asText());
                if (q == null) throw new IllegalArgumentException("no person '" + x.asText() + "'");
                if (child(q)) throw new IllegalArgumentException(q.path("name").asText() + " is a child: a guardian is an adult");
                if (!sharesSpace(root, p, q)) throw new IllegalArgumentException(q.path("name").asText() + " shares no space with " + p.path("name").asText());
                g.add(id(q));
            }
            if (g.isEmpty()) p.remove("guardians");
        }
        if (in.has("born")) {
            String b = in.path("born").asText("").strip();
            if (b.isEmpty()) p.remove("born");
            else {
                try { java.time.LocalDate.parse(b); } catch (Exception e) { throw new IllegalArgumentException("born is yyyy-MM-dd"); }
                p.put("born", b);
            }
        }
        if (in.has("tutorMode")) {
            if (in.path("tutorMode").asBoolean(false)) p.put("tutorMode", true);
            else p.remove("tutorMode");
        }
    }

    // ── Capabilities ──────────────────────────────────────────────────────────

    /** Who is in the house, as {@code callerId} may see it (null: a plugin's call, everything). */
    static Map<String, Object> list(Path file, String callerId) throws Exception {
        ObjectNode root = read(file);
        ObjectNode you = callerId == null ? null : find(root, callerId);
        if (callerId != null && you == null) throw new IllegalStateException("this conversation belongs to nobody in the house");
        boolean all = you == null || admin(you);
        List<Map<String, Object>> people = new ArrayList<>();
        for (JsonNode p : root.path("people")) {
            boolean self = you != null && id(p).equals(id(you));
            if (!all && !self && !canNotify(root, you, p)) continue;
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("id", id(p));
            m.put("name", p.path("name").asText());
            m.put("role", p.path("role").asText());
            String rel = p.path("relation").asText("");
            if (!rel.isBlank()) m.put("relation", rel);
            if (guest(p)) {
                m.put("expiresAt", p.path("expiresAt").asText(""));
                m.put("expired", expired(p, clock.get()));
            }
            if (all || self) {
                m.put("accounts", strings(p.path("accounts")));
                m.put("spaces", spacesOf(root, id(p)));
            }
            people.add(m);
        }
        Map<String, Object> spaces = new LinkedHashMap<>();
        for (var e : iterable(root.path("spaces").fields()))
            if (all || contains(e.getValue(), id(you))) spaces.put(e.getKey(), strings(e.getValue()));
        Map<String, Object> r = new LinkedHashMap<>();
        if (you != null) {
            Map<String, Object> y = new LinkedHashMap<>();
            y.put("id", id(you));
            y.put("name", you.path("name").asText());
            y.put("role", you.path("role").asText());
            String yRel = you.path("relation").asText("");
            if (!yRel.isBlank()) y.put("relation", yRel);
            r.put("you", y);
        }
        r.put("people", people);
        r.put("spaces", spaces);
        return r;
    }

    static Map<String, Object> add(Path file, JsonNode in) throws Exception {
        String name = in.path("name").asText("").strip();
        String account = in.path("channel").asText("").strip();
        String role = role(in.path("role").asText(MEMBER));
        String rel = in.hasNonNull("relation") ? relation(in.path("relation").asText("")) : "";
        if (name.isEmpty()) throw new IllegalArgumentException("name is required");
        if (!ACCOUNT.matcher(account).matches())
            throw new IllegalArgumentException("channel must be <channel>:<account id>, e.g. telegram:123456789 (the id the bot shows to whoever is not allowed yet)");
        ObjectNode root = read(file);
        JsonNode holder = holder(root, account);
        if (holder != null) throw new IllegalArgumentException(account + " is already " + holder.path("name").asText() + "'s");
        String base = slug(name).isEmpty() ? "pessoa" : slug(name), id = base;
        for (int n = 2; find(root, id) != null; n++) id = base + "-" + n;
        ObjectNode p = ((ArrayNode) root.get("people")).addObject();
        p.put("id", id);
        p.put("name", name);
        p.put("role", role);
        if (!rel.isEmpty()) p.put("relation", rel);
        if (GUEST.equals(role)) p.put("expiresAt", clock.get().plus(java.time.Duration.ofHours(guestHours(in))).toString());
        p.putArray("accounts").add(account);
        unrevoke(root, account);
        ObjectNode spaces = (ObjectNode) root.get("spaces");
        Set<String> members = new LinkedHashSet<>(strings(spaces.path(FAMILY)));
        for (JsonNode q : root.path("people")) if (admin(q)) members.add(id(q));
        members.add(id);
        ArrayNode family = spaces.putArray(FAMILY);
        members.forEach(family::add);
        store(file, root);
        Map<String, Object> res = new LinkedHashMap<>();
        res.put("added", id); res.put("name", name); res.put("role", role);
        if (!rel.isEmpty()) res.put("relation", rel);
        if (GUEST.equals(role)) res.put("expiresAt", p.path("expiresAt").asText());
        res.put("channel", account); res.put("spaces", List.of(FAMILY));
        return res;
    }

    // ── Invites (F2): whoever takes care of the house invites; the person joins by herself ──

    static final java.security.SecureRandom RANDOM = new java.security.SecureRandom();
    static final String CODE_CHARS = "ABCDEFGHJKMNPQRSTUVWXYZ23456789";   // no 0/O, 1/I/L: read aloud, typed by hand
    static final int CODE_LENGTH = 8, INVITE_HOURS = 24;

    /** person.invite {name, spaces?, role?, relation?} asked in session {@code by}: a one-time code, valid for a day, that she sends as /entrar <code>. */
    static Map<String, Object> invite(Path file, JsonNode in, java.time.Instant now, String by) throws Exception {
        String name = in.path("name").asText("").strip();
        if (name.isEmpty()) throw new IllegalArgumentException("name is required: who is invited");
        String role = role(in.path("role").asText(MEMBER));
        String rel = in.hasNonNull("relation") ? relation(in.path("relation").asText("")) : "";
        ObjectNode root = read(file);
        List<String> spaces = new ArrayList<>();
        for (JsonNode s : in.path("spaces")) {
            if (!root.path("spaces").has(s.asText())) throw new IllegalArgumentException("no space named '" + s.asText() + "'");
            spaces.add(s.asText());
        }
        if (spaces.isEmpty()) spaces.add(FAMILY);
        StringBuilder code = new StringBuilder();
        for (int i = 0; i < CODE_LENGTH; i++) code.append(CODE_CHARS.charAt(RANDOM.nextInt(CODE_CHARS.length())));
        ArrayNode invites = root.has("invites") ? (ArrayNode) root.get("invites") : root.putArray("invites");
        for (int i = invites.size() - 1; i >= 0; i--)                       // expired ones go
            if (java.time.Instant.parse(invites.get(i).path("expires").asText()).isBefore(now)) invites.remove(i);
        ObjectNode inv = invites.addObject();
        String expires = now.plus(java.time.Duration.ofHours(INVITE_HOURS)).toString();
        inv.put("code", code.toString()).put("name", name).put("role", role).put("expires", expires);
        if (GUEST.equals(role)) inv.put("expiresHours", guestHours(in));
        if (!rel.isEmpty()) inv.put("relation", rel);
        if (by != null) inv.put("by", by);
        spaces.forEach(inv.putArray("spaces")::add);
        store(file, root);
        Map<String, Object> res = new LinkedHashMap<>();
        res.put("code", code.toString()); res.put("name", name); res.put("role", role);
        if (!rel.isEmpty()) res.put("relation", rel);
        res.put("spaces", spaces); res.put("expires", expires);
        res.put("howTo", "she sends /entrar " + code + " to Kiwi, in a private conversation, within " + INVITE_HOURS + " hours; once");
        return res;
    }

    /**
     * channel.join {account, code} from channel {@code channel}: the invite's person joins with that
     * account (her spaces, her role); the code is spent. Null when the code is not a valid invite.
     */
    static Map<String, Object> join(Path file, String channel, JsonNode in, java.time.Instant now) throws Exception {
        String account = channel + ":" + in.path("account").asText("").strip();
        String code = in.path("code").asText("").strip().toUpperCase(java.util.Locale.ROOT);
        if (!ACCOUNT.matcher(account).matches() || code.isEmpty()) return null;
        ObjectNode root = read(file);
        ArrayNode invites = root.has("invites") ? (ArrayNode) root.get("invites") : root.putArray("invites");
        ObjectNode inv = null;
        for (int i = 0; i < invites.size(); i++)
            if (java.security.MessageDigest.isEqual(invites.get(i).path("code").asText().getBytes(), code.getBytes())) { inv = (ObjectNode) invites.get(i); invites.remove(i); break; }
        if (inv == null || java.time.Instant.parse(inv.path("expires").asText()).isBefore(now)) return null;
        if (holder(root, account) != null) return null;                    // already someone's
        String name = inv.path("name").asText();
        String base = slug(name).isEmpty() ? "pessoa" : slug(name), id = base;
        for (int n = 2; find(root, id) != null; n++) id = base + "-" + n;
        ObjectNode p = ((ArrayNode) root.get("people")).addObject();
        String joinedRole = role(inv.path("role").asText(MEMBER));
        p.put("id", id).put("name", name).put("role", joinedRole);
        if (GUEST.equals(joinedRole)) {
            int hrs = inv.path("expiresHours").asInt(guestDefaultHours);
            if (hrs <= 0 || hrs > guestMaxHours) hrs = guestDefaultHours;
            p.put("expiresAt", now.plus(java.time.Duration.ofHours(hrs)).toString());
        }
        String rel = inv.path("relation").asText("").strip();
        if (!rel.isEmpty()) p.put("relation", relation(rel));
        p.putArray("accounts").add(account);
        unrevoke(root, account);
        ObjectNode spaces = (ObjectNode) root.get("spaces");
        for (JsonNode s : inv.path("spaces")) {
            String spaceName = s.asText();
            Set<String> members = new LinkedHashSet<>(strings(spaces.path(spaceName)));
            if (FAMILY.equals(spaceName) || members.isEmpty()) {
                for (JsonNode q : root.path("people")) if (admin(q)) members.add(id(q));
            }
            members.add(id);
            ArrayNode a = spaces.putArray(spaceName);
            members.forEach(a::add);
        }
        store(file, root);
        String by = inv.path("by").asText("");                             // an invite without it: whoever runs the house
        for (JsonNode q : root.path("people")) if (by.isEmpty() && q.path("primary").asBoolean(false) && !sessions(root, q).isEmpty()) by = sessions(root, q).getFirst();
        return Map.of("joined", id, "name", name, "account", account, "spaces", strings(inv.path("spaces")), "session", sessions(root, p).getFirst(), "by", by);
    }

    /**
     * channel.link {account, conversation, space} from channel {@code channel}: "/espaco <space>" sent
     * in a group ties that group to the space ("-": unties it; empty: says what it is tied to). Only
     * an admin who is a member of the space. The answer is for her, in private.
     */
    static Map<String, Object> link(Path file, String channel, JsonNode in) throws Exception {
        String account = channel + ":" + in.path("account").asText("").strip();
        String group = channel + ":" + in.path("conversation").asText("").strip();
        String space = in.path("space").asText("").strip().toLowerCase(java.util.Locale.ROOT);
        ObjectNode root = read(file);
        JsonNode who = holder(root, account);
        if (who == null) throw new IllegalStateException("nobody in the house has " + account);
        ObjectNode groups = root.has("groups") && root.get("groups").isObject() ? (ObjectNode) root.get("groups") : root.putObject("groups");
        if (space.isEmpty())
            return Map.of("to", id(who), "text", groups.has(group) ? "Este grupo é do espaço " + groups.get(group).asText() + "."
                    : "Este grupo não está ligado a nenhum espaço: um admin manda /espaco <espaço> aqui.");
        if (!admin(who)) throw new IllegalStateException("só um admin liga um grupo a um espaço");
        if (space.equals("-")) {
            groups.remove(group);
            store(file, root);
            return Map.of("to", id(who), "text", "O grupo não é mais de nenhum espaço: ali o Kiwi não guarda nada.", "changed", true);
        }
        if (!root.path("spaces").has(space)) throw new IllegalArgumentException("não há espaço '" + space + "'");
        if (!contains(root.path("spaces").path(space), id(who))) throw new IllegalStateException("você não é membro de '" + space + "'");
        groups.put(group, space);
        store(file, root);
        return Map.of("to", id(who), "text", "Pronto: o grupo agora é do espaço " + space
                + ". Lá cada um fala por si, e só o que é de " + space + " aparece.", "changed", true);
    }

    static Map<String, Object> update(Path file, JsonNode in) throws Exception {
        ObjectNode root = read(file);
        ObjectNode p = existing(root, in.path("id").asText(""));
        if (!in.path("name").asText("").isBlank()) p.put("name", in.path("name").asText().strip());
        if (in.hasNonNull("role")) {
            String role = role(in.path("role").asText());
            if (!role.equals(ADMIN) && admin(p) && admins(root) == 1)
                throw new IllegalStateException("the house needs an admin: make someone else admin first");
            p.put("role", role);
        }
        if (in.has("relation")) {
            String rel = relation(in.path("relation").asText(""));
            if (rel.isEmpty()) p.remove("relation"); else p.put("relation", rel);
        }
        childFields(root, p, in);
        if (in.has("expiresHours")) {
            if (!guest(p)) throw new IllegalArgumentException("expiresHours is for a guest (role guest)");
            p.put("expiresAt", clock.get().plus(java.time.Duration.ofHours(guestHours(in))).toString());
        } else if (guest(p) && p.path("expiresAt").asText("").isBlank()) {
            p.put("expiresAt", clock.get().plus(java.time.Duration.ofHours(guestDefaultHours)).toString());
        }
        ArrayNode acc = (ArrayNode) p.path("accounts");
        String add = in.path("addChannel").asText("").strip(), remove = in.path("removeChannel").asText("").strip();
        if (!add.isEmpty()) {
            if (!ACCOUNT.matcher(add).matches()) throw new IllegalArgumentException("addChannel must be <channel>:<account id>");
            JsonNode other = holder(root, add);
            if (other != null && !id(other).equals(id(p))) throw new IllegalArgumentException(add + " is already " + other.path("name").asText() + "'s");
            if (other == null) { acc.add(add); unrevoke(root, add); }
        }
        if (!remove.isEmpty()) for (int i = acc.size() - 1; i >= 0; i--) if (acc.get(i).asText().equals(remove)) acc.remove(i);
        store(file, root);
        Map<String, Object> r = new LinkedHashMap<>(Map.of("updated", id(p), "name", p.path("name").asText(), "role", p.path("role").asText(), "accounts", strings(acc)));
        if (!p.path("relation").asText("").isBlank()) r.put("relation", p.path("relation").asText());
        if (child(p)) {
            Map<String, Object> lim = new LinkedHashMap<>();
            limits(root, p, lim);
            r.put("quiet", lim.getOrDefault("quiet", "-"));
            r.put("deny", lim.get("deny"));
            r.put("guardians", guardians(root, p));
            r.put("tutorMode", p.path("tutorMode").asBoolean(false));
        }
        if (guest(p)) r.put("expiresAt", p.path("expiresAt").asText(""));
        return r;
    }

    static Map<String, Object> remove(Path file, JsonNode in) throws Exception {
        ObjectNode root = read(file);
        ObjectNode p = existing(root, in.path("id").asText(""));
        if (admin(p) && admins(root) == 1)
            throw new IllegalStateException("the house needs an admin: " + p.path("name").asText() + " is the only one");
        ArrayNode list = (ArrayNode) root.get("people");
        for (int i = list.size() - 1; i >= 0; i--) if (id(list.get(i)).equals(id(p))) list.remove(i);
        ArrayNode revoked = root.path("revoked").isArray() ? (ArrayNode) root.get("revoked") : root.putArray("revoked");
        for (JsonNode a : p.path("accounts")) if (!contains(revoked, a.asText())) revoked.add(a.asText());
        for (var e : iterable(root.path("spaces").fields())) {
            ArrayNode m = (ArrayNode) e.getValue();
            for (int i = m.size() - 1; i >= 0; i--) if (m.get(i).asText().equals(id(p))) m.remove(i);
        }
        store(file, root);
        return Map.of("removed", id(p), "note", "her accounts no longer reach Kiwi; her files were kept");
    }

    static Map<String, Object> spaceSet(Path file, JsonNode in) throws Exception {
        String name = slug(in.path("name").asText(""));
        if (name.isEmpty()) throw new IllegalArgumentException("name is required");
        ObjectNode root = read(file);
        Set<String> members = new LinkedHashSet<>();
        for (JsonNode m : in.path("members")) members.add(id(existing(root, m.asText())));
        ObjectNode spaces = (ObjectNode) root.get("spaces");
        if (members.isEmpty()) spaces.remove(name);
        else { ArrayNode a = spaces.putArray(name); members.forEach(a::add); }
        store(file, root);
        return members.isEmpty() ? Map.of("removed", name) : Map.of("space", name, "members", List.copyOf(members));
    }

    /** A recado: whom it goes to and the text; refused when sender and receiver share no space. */
    static Map<String, Object> notice(Path file, String callerId, JsonNode in) throws Exception {
        ObjectNode root = read(file);
        String text = in.path("text").asText("").strip();
        if (text.isEmpty()) throw new IllegalArgumentException("text is required");
        ObjectNode from = callerId == null ? null : find(root, callerId);
        if (callerId != null && from == null) throw new IllegalStateException("this conversation belongs to nobody in the house");
        JsonNode to = named(root, in.path("to").asText(""), from);
        if (from != null && !canNotify(root, from, to))
            throw new IllegalStateException(from.path("name").asText() + " and " + to.path("name").asText()
                    + " share no space: a recado goes only to someone of a space you are in");
        String rel = from != null ? from.path("relation").asText("") : "";
        String who = from != null ? from.path("name").asText() + (rel.isBlank() ? "" : " (" + rel + ")") : "Kiwi";
        return Map.of("to", id(to), "name", to.path("name").asText(), "text", "Recado de " + who + ": " + text,
                "from", from == null ? "" : id(from), "fromName", who);
    }

    /**
     * channel.accounts {channel, prefix, accounts}: the channel's session prefix is kept, and each
     * account it allows by its own configuration that nobody holds goes to the primary admin.
     * True when the registry changed.
     */
    static boolean announce(Path file, JsonNode in) throws Exception {
        String channel = in.path("channel").asText("").strip(), prefix = in.path("prefix").asText(channel).strip();
        if (!channel.matches("[a-z][a-z0-9-]*") || !prefix.matches("[a-z][a-z0-9]*")) return false;
        ObjectNode root = read(file);
        boolean changed = false;
        ObjectNode channels = (ObjectNode) root.get("channels");
        if (!prefix.equals(channels.path(channel).asText(null))) { channels.put(channel, prefix); changed = true; }
        ObjectNode owner = primary(root);
        for (JsonNode a : in.path("accounts")) {
            String account = channel + ":" + a.asText("").strip();
            if (!ACCOUNT.matcher(account).matches() || holder(root, account) != null || owner == null
                    || contains(root.path("revoked"), account)) continue;          // a removed person's stays removed
            ((ArrayNode) owner.path("accounts")).add(account);
            changed = true;
        }
        if (changed) store(file, root);
        return changed;
    }

    // ── helpers ───────────────────────────────────────────────────────────────

    /** An account given to someone again is no longer revoked. */
    static void unrevoke(ObjectNode root, String account) {
        if (!root.path("revoked").isArray()) return;
        ArrayNode r = (ArrayNode) root.get("revoked");
        for (int i = r.size() - 1; i >= 0; i--) if (r.get(i).asText().equals(account)) r.remove(i);
    }

    static ObjectNode primary(ObjectNode root) {
        ObjectNode first = null;
        for (JsonNode p : root.path("people")) {
            if (!admin(p)) continue;
            if (p.path("primary").asBoolean(false)) return (ObjectNode) p;
            if (first == null) first = (ObjectNode) p;
        }
        return first;
    }

    static JsonNode named(ObjectNode root, String ref) { return named(root, ref, null); }

    static JsonNode named(ObjectNode root, String ref, JsonNode from) {
        String r = ref.strip();
        if (r.isEmpty()) throw new IllegalArgumentException("to is required (a person's id, name or relation; person.list shows them)");
        ObjectNode byId = find(root, r);
        if (byId != null) return byId;
        List<JsonNode> found = new ArrayList<>();
        for (JsonNode p : root.path("people")) {
            String n = fold(p.path("name").asText());
            if (n.equals(fold(r)) || n.startsWith(fold(r) + " ")) found.add(p);
        }
        if (found.isEmpty()) {
            String wantRel = relation(r);
            for (JsonNode p : root.path("people")) {
                if (from != null && !canNotify(root, from, p)) continue;
                String rel = p.path("relation").asText("");
                if (!rel.isBlank() && relation(rel).equals(wantRel)) found.add(p);
            }
        }
        if (found.size() == 1) return found.get(0);
        if (found.isEmpty()) throw new IllegalArgumentException("nobody called " + r + " in the house (person.list shows who is)");
        throw new IllegalArgumentException("several people match " + r + ": "
                + found.stream().map(p -> p.path("name").asText()).toList() + " — say which");
    }

    /** Normalizes a family relation to canonical English using config.relationAliases (empty = cleared). */
    static String relation(String raw) {
        if (raw == null) return "";
        String s = raw.strip();
        if (s.isEmpty()) return "";
        if (s.length() > 40 || CONTROL.matcher(s).find())
            throw new IllegalArgumentException("relation must be 1-40 printable characters");
        String low = s.toLowerCase(Locale.ROOT);
        Map<String, String> aliases = relationAliases;
        if (aliases.containsKey(low)) return aliases.get(low);
        String folded = fold(low);
        if (aliases.containsKey(folded)) return aliases.get(folded);
        return low;
    }

    static JsonNode holder(ObjectNode root, String account) {
        for (JsonNode p : root.path("people")) if (contains(p.path("accounts"), account)) return p;
        return null;
    }

    static String role(String r) {
        String v = r == null ? "" : r.strip().toLowerCase(Locale.ROOT);
        if (v.equals(MEMBER) || v.equals("membro")) return MEMBER;
        if (v.equals(ADMIN)) return ADMIN;
        if (v.equals(CHILD) || v.equals("crianca") || v.equals("criança")) return CHILD;
        if (v.equals(GUEST) || v.equals("convidado") || v.equals("visita")) return GUEST;
        throw new IllegalArgumentException("role is admin, member, child or guest");
    }

    static int admins(ObjectNode root) {
        int n = 0;
        for (JsonNode p : root.path("people")) if (admin(p)) n++;
        return n;
    }

    static ObjectNode find(ObjectNode root, String id) {
        for (JsonNode p : root.path("people")) if (id(p).equals(id)) return (ObjectNode) p;
        return null;
    }

    static ObjectNode existing(ObjectNode root, String id) {
        ObjectNode p = find(root, id.strip());
        if (p == null) throw new IllegalArgumentException("no person '" + id + "' (person.list shows the ids)");
        return p;
    }

    static boolean contains(JsonNode array, String value) {
        for (JsonNode v : array) if (v.asText().equals(value)) return true;
        return false;
    }

    static List<String> strings(JsonNode array) {
        List<String> l = new ArrayList<>();
        array.forEach(v -> l.add(v.asText()));
        return l;
    }

    static <T> Iterable<T> iterable(Iterator<T> it) { return () -> it; }

    static String fold(String s) {
        return java.text.Normalizer.normalize(s, java.text.Normalizer.Form.NFD).replaceAll("\\p{M}", "").toLowerCase(Locale.ROOT).strip();
    }

    static String slug(String s) {
        return fold(s == null ? "" : s).replaceAll("[^a-z0-9]+", "-").replaceAll("(^-+|-+$)", "");
    }

    /** Written whole, through a temp file and an atomic move: a reader never sees half a registry. */
    static void store(Path file, ObjectNode root) throws Exception {
        Files.createDirectories(file.getParent());
        Path tmp = file.resolveSibling(file.getFileName() + ".tmp");
        Files.writeString(tmp, KernelEvent.MAPPER.writerWithDefaultPrettyPrinter().writeValueAsString(root));
        Files.move(tmp, file, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
    }
}
