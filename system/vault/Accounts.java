// Part of the vault (//SOURCES Accounts.java). No JBang header (not an entry point).

import com.fasterxml.jackson.databind.JsonNode;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.*;
import java.util.stream.Stream;

/**
 * Accounts — whose key a request means, from the plugins' manifests and the kernel's stamp.
 *
 * A plugin declares its keys in plugin.json, each with an optional account list (docs/kiwi/family-f5-plano.md):
 *   "secrets": [{ "key": "EMAIL_SMTP_PASSWORD", "account": ["pessoal"], "help": "…" }]
 *   ["casa"]  (default, as always)  the one house key, stored as KEY
 *   ["pessoal"]                     the person's own: KEY@<id>; the primary keeps KEY (her key from before)
 *   ["pessoal", "casa"]             hers, else the house's
 *
 * Who asks comes only from the "principal" the AccessInterceptor stamps on a call made in a
 * conversation (F2): {id, primary, guarded, shared?}. No stamp (no access policy, or a plugin calling
 * without a conversation): everything is as before — one key per name. The model and the tools give
 * only the bare name; a name with "@" is never accepted.
 */
final class Accounts {

    static final String PERSONAL = "pessoal", HOUSE = "casa";

    /** One key as the manifests declare it; account null = declared with different accounts (refused). */
    record Decl(String key, List<String> account, String help, Set<String> plugins) {}

    /** The application's folder (the vault runs in system/vault); tests point it elsewhere. */
    static Path root = Path.of("..", "..");

    private static String signature = null;
    private static Map<String, Decl> decls = Map.of();

    private Accounts() {}

    // ── The manifests ─────────────────────────────────────────────────────────

    /** Reads system/* and tools/* manifests again when one of them changed (install, update, remove). */
    static synchronized void load() {
        List<Path> files = new ArrayList<>();
        for (String dir : List.of("system", "tools")) {
            Path d = root.resolve(dir);
            if (!Files.isDirectory(d)) continue;
            try (Stream<Path> s = Files.list(d)) {
                s.map(p -> p.resolve("plugin.json")).filter(Files::isRegularFile).sorted().forEach(files::add);
            } catch (Exception ignored) {}
        }
        StringBuilder sig = new StringBuilder();
        for (Path f : files) {
            try { sig.append(f).append(Files.getLastModifiedTime(f).toMillis()).append(Files.size(f)).append('|'); }
            catch (Exception ignored) {}
        }
        if (sig.toString().equals(signature)) return;
        Map<String, Decl> next = new LinkedHashMap<>();
        for (Path f : files) {
            try { declare(KernelEvent.MAPPER.readTree(f.toFile()), next); } catch (Exception ignored) {}
        }
        decls = next;
        signature = sig.toString();
    }

    /** Adds one manifest's secrets; a key two plugins declare with different accounts gets account null. */
    static void declare(JsonNode manifest, Map<String, Decl> into) {
        String plugin = manifest.path("id").asText("");
        for (JsonNode s : manifest.path("secrets")) {
            String key = s.path("key").asText("").strip();
            if (key.isEmpty() || plugin.isEmpty()) continue;
            List<String> account = account(s.path("account"));
            String help = s.path("help").asText("");
            Decl old = into.get(key);
            if (old == null) { into.put(key, new Decl(key, account, help, new TreeSet<>(Set.of(plugin)))); continue; }
            old.plugins().add(plugin);
            List<String> merged = old.account() != null && old.account().equals(account) ? account : null;
            into.put(key, new Decl(key, merged, old.help().isEmpty() ? help : old.help(), old.plugins()));
        }
    }

    /** A manifest's account list, lower case; nothing (or nothing known) is the house's, as always. */
    static List<String> account(JsonNode n) {
        List<String> out = new ArrayList<>();
        for (JsonNode a : n) {
            String v = a.asText("").strip().toLowerCase(Locale.ROOT);
            if ((v.equals(PERSONAL) || v.equals(HOUSE)) && !out.contains(v)) out.add(v);
        }
        return out.isEmpty() ? List.of(HOUSE) : List.copyOf(out);
    }

    /**
     * The declaration of a key; an undeclared key is the house's (as always). A manifest may declare
     * a family of keys by prefix ("WEB_LOGIN_*": one key per site): it covers a key no manifest
     * declares by its exact name — never one another plugin declared — and only a prefix of at
     * least MIN_PREFIX characters ending in "_" counts, so no plugin can claim every key.
     */
    static Decl decl(String key) {
        load();
        Decl d = decls.get(key);
        if (d != null) return d;
        for (Decl w : decls.values())
            if (isPrefix(w.key()) && key.startsWith(w.key().substring(0, w.key().length() - 1))
                    && key.length() > w.key().length() - 1)
                return new Decl(key, w.account(), w.help(), w.plugins());
        return new Decl(key, List.of(HOUSE), "", Set.of());
    }

    static final int MIN_PREFIX = 6;

    /** "WEB_LOGIN_*": upper case, digits and "_", at least MIN_PREFIX characters before "*", ending in "_*". */
    static boolean isPrefix(String key) {
        return key.endsWith("_*") && key.length() - 1 >= MIN_PREFIX && key.substring(0, key.length() - 1).matches("[A-Z][A-Z0-9_]*_");
    }

    /** The plugin id behind a connection: "email-sender-tool.client-1a2b" → "email-sender-tool". */
    static String caller(String source) {
        if (source == null) return "";
        int i = source.indexOf(".client-");
        return i > 0 ? source.substring(0, i) : source;
    }

    /** True when the plugin behind {@code source} declared {@code key} in its manifest. */
    static boolean declares(String source, String key) {
        return decl(key).plugins().contains(caller(source));
    }

    /** Each plugin with personal keys → those keys, in manifest order. */
    static Map<String, List<String>> personalByPlugin() {
        load();
        Map<String, List<String>> out = new TreeMap<>();
        for (Decl d : decls.values())
            if (d.account() != null && d.account().contains(PERSONAL))
                for (String p : d.plugins()) out.computeIfAbsent(p, k -> new ArrayList<>()).add(d.key());
        return out;
    }

    // ── Who asks → the stored name ────────────────────────────────────────────

    /** The stamp on a payload, or null (no stamp: as before). */
    static JsonNode principal(JsonNode payload) {
        JsonNode p = payload == null ? null : payload.get("principal");
        return p != null && p.isObject() ? p : null;
    }

    /** The stored name of {@code key} as {@code who}'s own; null when she has none here. */
    static String personal(String key, JsonNode who) {
        if (who == null || who.path("primary").asBoolean(false)) return key;   // as before
        if (who.path("shared").asBoolean(false)) return null;                   // never personal in a group
        String id = who.path("id").asText("").strip();
        return id.isEmpty() ? null : key + "@" + id;
    }

    /** The stored names to read for {@code who}, in order (empty: no account she may use). */
    static List<String> readNames(String key, JsonNode who) {
        Decl d = decl(key);
        if (d.account() == null) return List.of();
        List<String> out = new ArrayList<>();
        for (String a : d.account()) {
            String n = a.equals(PERSONAL) ? personal(key, who) : key;
            if (n != null && !out.contains(n)) out.add(n);
        }
        return out;
    }

    /** The stored name {@code who} writes {@code key} to; throws with the reason she may not. */
    static String writeName(String key, JsonNode who) {
        Decl d = decl(key);
        if (d.account() == null)
            throw new IllegalArgumentException(key + " is declared with different accounts by " + d.plugins() + ": refused");
        if (d.account().contains(PERSONAL)) {
            String n = personal(key, who);
            if (n != null) return n;
            if (!d.account().contains(HOUSE))
                throw new IllegalArgumentException(key + " is a personal account: it is set by its owner in a private conversation");
        }
        if (who == null || who.path("guarded").asBoolean(false)) return key;
        throw new IllegalArgumentException(key + " is the house's: only who runs the house sets it");
    }

    /** Refuses a name that tries to pick an account itself. */
    static void bare(String key) {
        if (key.contains("@")) throw new IllegalArgumentException("a key name never carries an account (no '@'): " + key);
    }
}
