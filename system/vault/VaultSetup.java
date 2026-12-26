///usr/bin/env jbang "$0" "$@" ; exit $?
//JAVA 26+
//DEPS com.fasterxml.jackson.core:jackson-databind:2.17.2
//DEPS com.fasterxml.jackson.datatype:jackson-datatype-jsr310:2.17.2
//SOURCES VaultPlugin.java

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.io.*;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.util.*;

/**
 * VaultSetup — the vault's setup step (plugin.json "setup"), run by the platform's Onboard before
 * the kernel starts: the secrets the application's plugins declare ("secrets": [{key, prompt}])
 * go straight into the encrypted store, with the vault's own format and key (VaultPlugin).
 *
 * Gets MK8_APP_DIR (the application) from the Onboard; the store follows MK8_VAULT_DIR and
 * KIWI_VAULT_KEY like the running vault.
 *
 *   --check   which plugins still miss secrets (exit 1 when any does; nothing is asked)
 *   (none)    for each plugin missing secrets: configure now? then each one, masked; Enter skips
 *   --all     every plugin's secrets, without asking per plugin (Enter keeps the stored value)
 * Without --check it also offers to protect a vault.key in plain text (Enter: no).
 *
 * A secret skipped here is not lost: the vault asks for it in the chat (secret.elicit) the first
 * time a plugin needs it. Values are never printed.
 */
public class VaultSetup {

    static final ObjectMapper MAPPER = new ObjectMapper();
    static final List<String> SCAN_EXCLUDE = List.of("workspace", "data", "logs");

    /** house: the house's key (no "account", or one with "casa") — the only kind the environment may give. */
    record Field(String key, String prompt, boolean house) {}
    record Need(String pluginId, List<Field> fields) {}

    public static void main(String[] args) throws Exception {
        String app = System.getenv("MK8_APP_DIR");
        if (app == null || app.isBlank()) { System.out.println("run through the Onboard (jbang mk8 onboard <app>): MK8_APP_DIR is not set"); System.exit(2); }
        List<String> a = Arrays.asList(args);
        Path vaultDir = VaultPlugin.vaultDir(System.getenv("MK8_VAULT_DIR"));
        List<Need> needs = declared(Path.of(app));
        Map<String, String> stored = read(vaultDir);

        warnBoth(needs, stored);
        if (a.contains("--check")) {
            List<String> missing = needs.stream().filter(n -> !missing(n, stored).isEmpty()).map(Need::pluginId).toList();
            if (needs.isEmpty()) System.out.println("no plugin here declares secrets");
            else if (missing.isEmpty()) System.out.println("all " + needs.size() + " plugins have their secrets");
            else System.out.println("missing for " + String.join(", ", missing) + " (asked in the chat when first used)");
            System.exit(missing.isEmpty() ? 0 : 1);
        }
        int code = ask(needs, stored, vaultDir, a.contains("--all"));
        offerProtection(vaultDir.resolve("vault.key"));
        System.exit(code);
    }

    /** An existing key in plain text: kept by the system from now on, only if the owner says so. */
    static void offerProtection(Path keyFile) throws Exception {
        if (!VaultPlugin.plainKey(keyFile)) return;
        System.out.println("    ! " + keyFile + " is plain text: a copy of the folder opens the vault.");
        System.out.println("      Protected (" + VaultPlugin.SCHEME + "), it opens only in this computer account: on another computer, or after");
        System.out.println("      reinstalling the system, the secrets are entered again. Every application that uses this folder needs vault 1.6.0+.");
        if (!confirm("      Protect it now?")) { System.out.println("      Kept as it is."); return; }
        try { VaultPlugin.protectKey(keyFile); System.out.println("    ✓ vault.key is protected"); }
        catch (Exception e) { System.out.println("    ✗ kept as it is: " + e.getMessage() + ". Another way: keep the key in KIWI_VAULT_KEY"); }
    }

    /** Every installed plugin's "secrets" block, in folder order. */
    static List<Need> declared(Path appDir) throws IOException {
        List<Path> manifests;
        try (var w = Files.walk(appDir)) {
            manifests = w.filter(p -> p.getFileName().toString().equals("plugin.json"))
                    .filter(p -> !excluded(appDir.relativize(p.getParent()))).sorted().toList();
        }
        List<Need> out = new ArrayList<>();
        for (Path pf : manifests) {
            JsonNode j;
            try { j = MAPPER.readTree(pf.toFile()); } catch (Exception e) { continue; }
            List<Field> fields = new ArrayList<>();
            for (JsonNode s : j.path("secrets")) {
                String key = s.path("key").asText("").strip();
                if (key.endsWith("*")) continue;                    // a family of keys (one per site): set from the chat
                if (!key.isEmpty()) fields.add(new Field(key, s.path("prompt").asText("value for " + key).strip(), house(s)));
            }
            if (!fields.isEmpty()) out.add(new Need(j.path("id").asText(pf.getParent().getFileName().toString()), List.copyOf(fields)));
        }
        return out;
    }

    static boolean excluded(Path rel) {
        for (Path part : rel) {
            String n = part.toString();
            if (n.startsWith(".") || n.startsWith("_") || SCAN_EXCLUDE.contains(n)) return true;
        }
        return false;
    }

    /** The house's key: no "account", or one with "casa" (the kernel passes only such a key on from .env). */
    static boolean house(JsonNode s) {
        JsonNode acc = s.path("account");
        if (!acc.isArray() || acc.isEmpty()) return true;
        for (JsonNode a : acc) if (Accounts.HOUSE.equals(a.asText())) return true;
        return false;
    }

    /** What a plugin still lacks. A house key set in the environment counts (the kernel passes a declared
     *  house key on from .env, read after the vault), so it is not asked again here; a person's own key
     *  never comes from the environment. */
    static List<Field> missing(Need n, Map<String, String> stored) {
        return n.fields().stream().filter(f -> isBlank(stored.get(f.key())) && !(f.house() && !isBlank(System.getenv(f.key())))).toList();
    }

    /** House keys set both in the vault and in the environment: the vault's is used — names only, never values. */
    static List<String> inBoth(List<Need> needs, Map<String, String> stored) {
        return needs.stream().flatMap(n -> n.fields().stream()).filter(Field::house).map(Field::key).distinct()
                .filter(k -> !isBlank(stored.get(k)) && !"-".equals(stored.get(k).strip()) && !isBlank(System.getenv(k))).sorted().toList();
    }

    static void warnBoth(List<Need> needs, Map<String, String> stored) {
        for (String k : inBoth(needs, stored))
            System.out.println("    ! " + k + " is in the vault and in .env: the vault's is used — keep it in one place (one key, one value)");
    }

    static boolean isBlank(String s) { return s == null || s.isBlank(); }

    static Map<String, String> read(Path vaultDir) {
        try {
            Path file = vaultDir.resolve("secrets.enc");
            return Files.isRegularFile(file) ? VaultPlugin.loadFrom(file, VaultPlugin.key(vaultDir.resolve("vault.key"))) : Map.of();
        } catch (Exception e) {
            return Map.of();
        }
    }

    /** Adds {@code updates} to the store, keeping every other secret. */
    static void store(Path vaultDir, Map<String, String> updates) throws Exception {
        Files.createDirectories(vaultDir);
        VaultPlugin.restrict(vaultDir);
        byte[] key = VaultPlugin.key(vaultDir.resolve("vault.key"));
        Path file = vaultDir.resolve("secrets.enc");
        Map<String, String> all = Files.isRegularFile(file) ? new LinkedHashMap<>(VaultPlugin.loadFrom(file, key)) : new LinkedHashMap<>();
        all.putAll(updates);
        VaultPlugin.saveTo(file, all, key);
    }

    static int ask(List<Need> needs, Map<String, String> stored, Path vaultDir, boolean all) throws Exception {
        if (needs.isEmpty()) { System.out.println("    (no plugin here declares secrets)"); return 0; }
        Map<String, String> updates = new LinkedHashMap<>();
        Map<String, String> known = new HashMap<>(stored);              // a key shared by plugins is asked once
        for (Need n : needs) {
            List<Field> miss = missing(n, known);
            if (miss.isEmpty() && !all) { System.out.println("    ✓ " + n.pluginId() + ": secrets already set"); continue; }
            List<Field> target = miss.isEmpty() ? n.fields().stream().filter(f -> !updates.containsKey(f.key())).toList() : miss;
            if (target.isEmpty()) continue;
            if (!all) {
                System.out.println("    • " + n.pluginId() + " uses " + String.join(", ", target.stream().map(Field::key).toList()));
                if (!confirm("      Store them in the vault now?")) {
                    System.out.println("      Skipped — asked in the chat when first used.");
                    continue;
                }
            }
            for (Field f : target) {
                String cur = stored.get(f.key());
                String v = readSecret("      " + f.key() + " (" + f.prompt() + ")"
                        + (cur != null && !cur.isBlank() ? " [Enter keeps the stored one]: " : " [Enter skips]: ")).strip();
                if (!v.isEmpty()) { updates.put(f.key(), v); known.put(f.key(), v); }
            }
        }
        if (!updates.isEmpty()) {
            store(vaultDir, updates);
            System.out.println("    ✓ " + updates.size() + " secret(s) stored in " + vaultDir.resolve("secrets.enc"));
        }
        return 0;
    }

    // ── Terminal: masked at a console; unbuffered stdin otherwise ────────────

    static final InputStream STDIN = new FileInputStream(FileDescriptor.in);

    static String readSecret(String prompt) {
        Console c = System.console();
        if (c != null) { char[] v = c.readPassword("%s", prompt); return v == null ? "" : new String(v); }
        return readPlain(prompt);
    }

    static boolean confirm(String q) {
        Console c = System.console();
        String a = (c != null ? Objects.requireNonNullElse(c.readLine("%s [y/N]: ", q), "") : readPlain(q + " [y/N]: "))
                .strip().toLowerCase(Locale.ROOT);
        return a.startsWith("y") || a.startsWith("s");
    }

    static String readPlain(String prompt) {
        System.out.print(prompt);
        System.out.flush();
        try {
            ByteArrayOutputStream line = new ByteArrayOutputStream();
            for (int b; (b = STDIN.read()) != -1 && b != '\n'; ) if (b != '\r') line.write(b);
            return line.toString(StandardCharsets.UTF_8);
        } catch (IOException e) { return ""; }
    }
}
