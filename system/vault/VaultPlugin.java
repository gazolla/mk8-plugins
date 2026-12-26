///usr/bin/env jbang "$0" "$@" ; exit $?
//JAVA 26+
//DEPS com.fasterxml.jackson.core:jackson-databind:2.17.2
//DEPS com.fasterxml.jackson.datatype:jackson-datatype-jsr310:2.17.2
//SOURCES ../../../../kernel/KernelEvent.java
//SOURCES ../../../../kernel/Log.java
//SOURCES ../../../../kernel/interceptors/plugin/PluginConfig.java
//SOURCES ../../../../kernel/interceptors/plugin/PluginBase.java
//SOURCES Accounts.java
//RUNTIME_OPTIONS --enable-native-access=ALL-UNNAMED

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import javax.crypto.Cipher;
import javax.crypto.spec.GCMParameterSpec;
import javax.crypto.spec.SecretKeySpec;
import java.io.IOException;
import java.io.OutputStream;
import java.lang.foreign.*;
import java.lang.invoke.MethodHandle;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.nio.file.attribute.*;
import java.security.SecureRandom;
import java.util.*;
import java.util.concurrent.TimeUnit;

/**
 * VaultPlugin — secrets store for the Kiwi distro.
 *
 * Holds API keys / passwords that generated tools need, so secrets never live in plugin.json
 * (committable) and never reach the LLM provider. Capabilities (nested invoke {name, input:{…}}):
 *   secret.set  {key, value}  → stores the secret           → {"result":"stored: <key>"}
 *   secret.get  {key}         → returns the value           → {"result":"<value>"}  (or capability.error)
 *   secret.has  {key}         → existence check             → {"result":"true|false"}
 *   secret.connections {}     → the asker's personal connections, never values
 *   secret.forget {plugin}    → removes the asker's personal keys of that plugin
 *
 * Whose key (Accounts.java): a key is the house's (KEY) unless its manifest says "account":
 * ["pessoal"] — then it is the asker's (KEY@<id>; the primary keeps KEY), from the kernel's
 * "principal" stamp, never from the name (an "@" in a name is refused). Only a plugin that declared
 * a key reads its value.
 *
 * Storage: ~/.kiwi/secrets.enc (MK8_VAULT_DIR moves it) — AES-256-GCM encrypted JSON map, file perms 0600. The AES key is
 * read from env KIWI_VAULT_KEY (base64-32B) if set, else auto-generated into ~/.kiwi/vault.key (0600).
 * vault.key is the key in plain text, or — "scheme:rest" — kept by the system for this account, so a
 * copy of the folder does not open the vault: Windows DPAPI, macOS Keychain, Linux Secret Service.
 * A new key is born protected on Windows; an existing one only when the owner says so (VaultSetup).
 * Values are NEVER logged (only keys/ops). This is local at-rest protection.
 */
public class VaultPlugin {

    static final String SOURCE_ID = "vault";
    static final String EVT_SET = "capability.system.secret.set";
    static final String EVT_GET = "capability.system.secret.get";
    static final String EVT_HAS = "capability.system.secret.has";
    static final String EVT_TAKE = "capability.system.secret.take";
    static final String EVT_REQUEST = "capability.system.secret.request";
    static final String EVT_CONNECTIONS = "capability.system.secret.connections";
    static final String EVT_FORGET  = "capability.system.secret.forget";
    static final String EVT_ELICIT  = "secret.elicit"; // broadcast → gateways capture out-of-band

    // ~/.kiwi, or MK8_VAULT_DIR (e.g. a test instance that must not touch the owner's secrets).
    static final Path VAULT_DIR    = vaultDir(System.getenv("MK8_VAULT_DIR"));
    static Path SECRETS_FILE = VAULT_DIR.resolve("secrets.enc");   // not final: the tests use a temporary store
    static Path KEY_FILE     = VAULT_DIR.resolve("vault.key");

    static final int    GCM_IV_BYTES  = 12;
    static final int    GCM_TAG_BITS   = 128;
    static final Object LOCK           = new Object();
    static final SecureRandom RNG      = new SecureRandom();

    public static void main(String[] args) throws Exception {
        KernelEvent.initLogging();
        ensureDir();
        Log.rawInfo("[VAULT] Starting. Store: " + SECRETS_FILE);
        if (plainKey(KEY_FILE)) Log.rawInfo("[VAULT] " + KEY_FILE + " is plain text: a copy of the folder opens the vault. "
                + "Protect it with 'jbang mk8 onboard <app>', or keep the key elsewhere, in KIWI_VAULT_KEY.");
        PluginBase.run("plugin.json", KernelEvent.DEFAULT_SOCKET, VaultPlugin::handle);
    }

    static void handle(String json, OutputStream out) throws Exception {
        Log.configure(SOURCE_ID, out);
        KernelEvent event = KernelEvent.MAPPER.readValue(json, KernelEvent.class);
        switch (event.type()) {
            case EVT_SET     -> handleSet(event, out);
            case EVT_GET     -> handleGet(event, out, false);
            case EVT_TAKE    -> handleGet(event, out, true);
            case EVT_HAS     -> handleHas(event, out);
            case EVT_REQUEST -> handleRequest(event, out);
            case EVT_CONNECTIONS -> handleConnections(event, out);
            case EVT_FORGET  -> handleForget(event, out);
            default -> { /* ignore (bid auto-handled by PluginBase) */ }
        }
    }

    /**
     * secret.request {key, prompt} — does NOT take a value. Broadcasts a secret.elicit carrying the
     * requester's sessionId so the gateway (console/telegram) can capture the user's next message
     * OUT-OF-BAND (the value goes straight to secret.set, never through the LLM).
     */
    static void handleRequest(KernelEvent event, OutputStream out) throws Exception {
        JsonNode in = input(event);
        String key    = in.path("key").asText("").trim();
        String prompt = in.path("prompt").asText("Please provide the secret value for " + key);
        if (key.isEmpty()) { error(event, "key is required", out); return; }
        String name;
        try { Accounts.bare(key); name = Accounts.writeName(key, who(event)); }
        catch (IllegalArgumentException e) { error(event, e.getMessage(), out); return; }
        String help = Accounts.decl(key).help();
        if (!help.isBlank() && !prompt.contains(help)) prompt = prompt + "\n\n" + help;

        String session = event.sessionId() == null ? "" : event.sessionId();
        boolean alreadySet = false;
        try { synchronized (LOCK) { alreadySet = loadOrThrow().containsKey(name); } } catch (Exception ignored) {}
        String elicit = KernelEvent.MAPPER.writeValueAsString(Map.of(
                "sessionId", session, "key", key, "prompt", prompt));
        PluginBase.publish(KernelEvent.withSession(EVT_ELICIT, elicit, SOURCE_ID, event.sessionId()), out);
        Log.rawInfo("[VAULT] elicit requested key=" + key + " session=" + session + (alreadySet ? " (already set)" : ""));
        result(event, "elicitation requested for " + key
                + (alreadySet ? " (already set in vault; wait for user reply)" : ""), out);
    }

    /** Who asks: the kernel's stamp (null: none — as before). */
    static JsonNode who(KernelEvent e) {
        try { return Accounts.principal(KernelEvent.MAPPER.readTree(e.payload())); } catch (Exception x) { return null; }
    }

    static JsonNode input(KernelEvent e) throws Exception {
        JsonNode p = KernelEvent.MAPPER.readTree(e.payload());
        return p.has("input") ? p.get("input") : p;
    }

    static void handleSet(KernelEvent event, OutputStream out) throws Exception {
        JsonNode in = input(event);
        String key   = in.path("key").asText("").trim();
        String value = in.path("value").asText("");
        if (key.isEmpty())   { error(event, "key is required", out); return; }
        if (value.isEmpty()) { error(event, "value is required", out); return; }
        String name;
        try { Accounts.bare(key); name = Accounts.writeName(key, who(event)); }
        catch (IllegalArgumentException e) { error(event, e.getMessage(), out); return; }

        try {
            synchronized (LOCK) {
                Map<String, String> store = loadOrThrow();
                store.put(name, value);
                save(store);
            }
            Log.rawInfo("[VAULT] set key=" + name + " (value redacted)");          // never log the value
            result(event, "stored: " + key, out);
        } catch (Exception e) {
            Log.rawError("[VAULT] set failed (preserving store): " + e.getMessage());
            error(event, "vault unavailable: " + e.getMessage(), out);
        }
    }

    /** secret.get — and, {@code take}, secret.take: the value, deleted from the store at once (a one-time code). */
    static void handleGet(KernelEvent event, OutputStream out, boolean take) throws Exception {
        String key = input(event).path("key").asText("").trim();
        if (key.isEmpty()) { error(event, "key is required", out); return; }
        try { Accounts.bare(key); }
        catch (IllegalArgumentException e) { error(event, e.getMessage(), out); return; }
        if (!Accounts.declares(event.source(), key)) {
            Log.rawInfo("[VAULT] get key=" + key + " refused: " + Accounts.caller(event.source()) + " did not declare it");
            error(event, Accounts.caller(event.source()) + " did not declare " + key + " in its plugin.json secrets", out);
            return;
        }
        List<String> names = Accounts.readNames(key, who(event));

        try {
            String value = null, hit = null;
            synchronized (LOCK) {
                Map<String, String> store = loadOrThrow();
                for (String n : names) if ((value = store.get(n)) != null) { hit = n; break; }
                if (take && hit != null) { store.remove(hit); save(store); }
            }
            if (value == null) {
                Log.rawInfo("[VAULT] get key=" + key + " → MISS");
                boolean personal = Accounts.decl(key).account() != null && Accounts.decl(key).account().contains(Accounts.PERSONAL);
                error(event, "no secret: " + key + (personal && who(event) != null
                        ? " — this person's own account is not connected yet (ask her with secret.request; never another person's)" : ""), out);
                return;
            }
            Log.rawInfo("[VAULT] " + (take ? "take" : "get") + " key=" + hit + " → HIT (value redacted" + (take ? ", deleted)" : ")"));
            result(event, value, out);
        } catch (Exception e) {
            Log.rawError("[VAULT] get failed: " + e.getMessage());
            error(event, "vault unavailable: " + e.getMessage(), out);
        }
    }

    static void handleHas(KernelEvent event, OutputStream out) throws Exception {
        String key = input(event).path("key").asText("").trim();
        try {
            boolean has;
            if (key.contains("@")) { error(event, "a key name never carries an account (no '@'): " + key, out); return; }
            List<String> names = Accounts.readNames(key, who(event));
            synchronized (LOCK) { Map<String, String> store = loadOrThrow(); has = !key.isEmpty() && names.stream().anyMatch(store::containsKey); }
            Log.rawInfo("[VAULT] has key=" + key + " → " + has);
            result(event, String.valueOf(has), out);
        } catch (Exception e) {
            Log.rawError("[VAULT] has failed: " + e.getMessage());
            error(event, "vault unavailable: " + e.getMessage(), out);
        }
    }

    /** secret.connections {} — each plugin with personal keys, and whether the asker connected it. Never values. */
    static void handleConnections(KernelEvent event, OutputStream out) throws Exception {
        JsonNode who = who(event);
        if (who != null && who.path("shared").asBoolean(false)) {
            error(event, "connections are personal: ask in a private conversation", out); return;
        }
        Map<String, List<String>> plugins = Accounts.personalByPlugin();
        if (plugins.isEmpty()) { result(event, "No installed plugin uses a personal account.", out); return; }
        StringBuilder sb = new StringBuilder();
        try {
            synchronized (LOCK) {
                Map<String, String> store = loadOrThrow();
                plugins.forEach((plugin, keys) -> {
                    boolean on = keys.stream().allMatch(k -> { String n = Accounts.personal(k, who); return n != null && store.containsKey(n); });
                    sb.append(on ? "✅ " : "⬜ ").append(plugin).append(on ? " — connected" : " — not connected").append('\n');
                });
            }
        } catch (Exception e) { error(event, "vault unavailable: " + e.getMessage(), out); return; }
        result(event, sb.toString().strip(), out);
    }

    /** secret.forget {plugin} — removes the asker's own keys of that plugin (her "disconnect"). */
    static void handleForget(KernelEvent event, OutputStream out) throws Exception {
        String plugin = input(event).path("plugin").asText("").strip();
        JsonNode who = who(event);
        List<String> keys = Accounts.personalByPlugin().get(plugin);
        if (keys == null) { error(event, plugin + " has no personal account to disconnect", out); return; }
        List<String> names = new ArrayList<>();
        for (String k : keys) {
            String n = Accounts.personal(k, who);
            if (n == null) { error(event, "disconnect in a private conversation, as the account's owner", out); return; }
            names.add(n);
        }
        int removed = 0;
        try {
            synchronized (LOCK) {
                Map<String, String> store = loadOrThrow();
                for (String n : names) if (store.remove(n) != null) removed++;
                if (removed > 0) save(store);
            }
        } catch (Exception e) { error(event, "vault unavailable: " + e.getMessage(), out); return; }
        Log.rawInfo("[VAULT] forget plugin=" + plugin + " removed=" + names);
        result(event, removed == 0 ? plugin + " was not connected" : plugin + " disconnected (" + removed + " key(s) removed)", out);
    }

    // ── Replies ─────────────────────────────────────────────────────────────

    static void result(KernelEvent origin, String value, OutputStream out) throws Exception {
        PluginBase.publish(KernelEvent.withCorrelation("capability.result",
                KernelEvent.MAPPER.writeValueAsString(Map.of("result", value)),
                SOURCE_ID, origin.correlationId(), origin.sessionId()), out);
    }

    static void error(KernelEvent origin, String reason, OutputStream out) {
        try {
            PluginBase.publish(KernelEvent.withCorrelation("capability.error",
                    KernelEvent.MAPPER.writeValueAsString(Map.of("reason", reason)),
                    SOURCE_ID, origin.correlationId(), origin.sessionId()), out);
        } catch (Exception ignored) {}
    }

    // ── Encrypted storage ─────────────────────────────────────────────────────

    static Map<String, String> load() {
        return loadOrThrow();
    }

    static Map<String, String> loadOrThrow() {
        try {
            return loadFrom(SECRETS_FILE, key());
        } catch (Exception e) {
            throw new IllegalStateException("decrypt/load failed: " + e.getMessage(), e);
        }
    }

    static Map<String, String> loadFrom(Path file, byte[] rawKey) throws Exception {
        if (!Files.exists(file)) return new LinkedHashMap<>();
        byte[] blob = Files.readAllBytes(file);
        byte[] plain = decryptWith(blob, rawKey);
        return KENV(plain);
    }

    @SuppressWarnings("unchecked")
    static Map<String, String> KENV(byte[] plain) throws Exception {
        return KernelEvent.MAPPER.readValue(plain, LinkedHashMap.class);
    }

    static void save(Map<String, String> store) throws Exception {
        saveTo(SECRETS_FILE, store, key());
    }

    static void saveTo(Path target, Map<String, String> store, byte[] rawKey) throws Exception {
        Files.createDirectories(target.getParent());
        restrict(target.getParent());
        byte[] plain = KernelEvent.MAPPER.writeValueAsBytes(store);
        byte[] blob  = encryptWith(plain, rawKey);
        Path tmp = target.resolveSibling(target.getFileName() + ".tmp");
        Path bak = target.resolveSibling(target.getFileName() + ".bak");
        Files.write(tmp, blob);
        restrict(tmp);
        if (Files.exists(target)) {
            Files.copy(target, bak, StandardCopyOption.REPLACE_EXISTING);
            restrict(bak);
        }
        try {
            Files.move(tmp, target, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
        } catch (AtomicMoveNotSupportedException ignored) {
            Files.move(tmp, target, StandardCopyOption.REPLACE_EXISTING);
        }
        restrict(target);
    }

    static byte[] encrypt(byte[] plain) throws Exception {
        return encryptWith(plain, key());
    }

    static byte[] encryptWith(byte[] plain, byte[] rawKey) throws Exception {
        byte[] iv = new byte[GCM_IV_BYTES];
        RNG.nextBytes(iv);
        Cipher c = Cipher.getInstance("AES/GCM/NoPadding");
        c.init(Cipher.ENCRYPT_MODE, new SecretKeySpec(rawKey, "AES"), new GCMParameterSpec(GCM_TAG_BITS, iv));
        byte[] ct = c.doFinal(plain);
        byte[] out = new byte[iv.length + ct.length];
        System.arraycopy(iv, 0, out, 0, iv.length);
        System.arraycopy(ct, 0, out, iv.length, ct.length);
        return out;
    }

    static byte[] decrypt(byte[] blob) throws Exception {
        return decryptWith(blob, key());
    }

    static byte[] decryptWith(byte[] blob, byte[] rawKey) throws Exception {
        if (blob == null || blob.length <= GCM_IV_BYTES)
            throw new IllegalStateException("corrupt or truncated secret store");
        byte[] iv = Arrays.copyOfRange(blob, 0, GCM_IV_BYTES);
        byte[] ct = Arrays.copyOfRange(blob, GCM_IV_BYTES, blob.length);
        Cipher c = Cipher.getInstance("AES/GCM/NoPadding");
        c.init(Cipher.DECRYPT_MODE, new SecretKeySpec(rawKey, "AES"), new GCMParameterSpec(GCM_TAG_BITS, iv));
        return c.doFinal(ct);
    }

    static Path vaultDir(String override) {
        return override != null && !override.isBlank() ? Path.of(override) : Path.of(System.getProperty("user.home"), ".kiwi");
    }

    /** 32-byte AES key from env KIWI_VAULT_KEY (base64) or an auto-generated key file (0600). */
    static byte[] key() throws Exception {
        return key(KEY_FILE);
    }

    static byte[] key(Path keyFile) throws Exception {
        String env = System.getenv("KIWI_VAULT_KEY");
        if (env != null && !env.isBlank()) return Base64.getDecoder().decode(env.trim());
        if (Files.exists(keyFile)) return openKey(Files.readString(keyFile).trim());
        Files.createDirectories(keyFile.getParent());
        restrict(keyFile.getParent());
        byte[] k = new byte[32];
        RNG.nextBytes(k);
        String text = Base64.getEncoder().encodeToString(k);
        if (WINDOWS) try { text = protect(k); } catch (Exception e) { Log.rawError("[VAULT] new key left in plain text: " + e.getMessage()); }
        writeKey(keyFile, text);
        return k;
    }

    // ── The key kept by the system ────────────────────────────────────────────

    static final boolean WINDOWS = System.getProperty("os.name").startsWith("Windows");
    static final boolean MAC     = System.getProperty("os.name").startsWith("Mac");
    static final String  SCHEME  = WINDOWS ? "dpapi" : MAC ? "keychain" : "secret-service";
    static final String  SERVICE = "mk8-vault";
    static final int     STORE_SECONDS = 20;              // a locked store may wait for a person who is not there

    /** An existing key file in plain text (KIWI_VAULT_KEY, when set, is used instead of it). */
    static boolean plainKey(Path keyFile) throws Exception {
        String env = System.getenv("KIWI_VAULT_KEY");
        return (env == null || env.isBlank()) && Files.exists(keyFile) && Files.readString(keyFile).indexOf(':') < 0;
    }

    /** The key a key file's text means. One the system refuses is an error, never a new key: that would lose the secrets. */
    static byte[] openKey(String text) throws Exception {
        int i = text.indexOf(':');
        if (i < 0) return Base64.getDecoder().decode(text);
        String scheme = text.substring(0, i), rest = text.substring(i + 1);
        try {
            if (!scheme.equals(SCHEME)) throw new IllegalStateException("this system has no " + scheme);
            byte[] k = WINDOWS ? dpapi("CryptUnprotectData", Base64.getDecoder().decode(rest)) : Base64.getDecoder().decode(fetch(rest));
            if (k.length != 32) throw new IllegalStateException("not a 32-byte key");
            return k;
        } catch (Exception e) {
            throw new IllegalStateException("vault.key opens only in the computer account that protected it (" + scheme + "): " + e.getMessage()
                    + ". Use that account, or move vault.key and secrets.enc away and enter the secrets again", e);
        }
    }

    /** Protects an existing plain key. The file changes only after the protected key was read back and compared. */
    static void protectKey(Path keyFile) throws Exception {
        writeKey(keyFile, protect(openKey(Files.readString(keyFile).trim())));
    }

    /** The key file's text for a key kept by the system, already proven to open. */
    static String protect(byte[] k) throws Exception {
        String rest;
        if (WINDOWS) rest = Base64.getEncoder().encodeToString(dpapi("CryptProtectData", k));
        else {
            rest = UUID.randomUUID().toString();
            String value = Base64.getEncoder().encodeToString(k);
            // the value goes by standard input: a command line is visible to other processes
            if (MAC) tool("add-generic-password -U -s " + SERVICE + " -a " + rest + " -w " + value + "\n", "/usr/bin/security", "-i");
            else tool(value, "secret-tool", "store", "--label=MK8 vault key", "service", SERVICE, "account", rest);
        }
        String text = SCHEME + ":" + rest;
        if (!Arrays.equals(k, openKey(text))) throw new IllegalStateException("the protected key does not read back the same");
        return text;
    }

    static String fetch(String id) throws Exception {
        return MAC ? tool("", "/usr/bin/security", "find-generic-password", "-s", SERVICE, "-a", id, "-w")
                   : tool("", "secret-tool", "lookup", "service", SERVICE, "account", id);
    }

    /** Runs the system's own command; its output is a key, so an error never repeats it. */
    static String tool(String input, String... cmd) throws Exception {
        Process p;
        try { p = new ProcessBuilder(cmd).redirectError(ProcessBuilder.Redirect.DISCARD).start(); }
        catch (IOException e) { throw new IllegalStateException(cmd[0] + " is not installed"); }
        try (var w = p.getOutputStream()) { w.write(input.getBytes(StandardCharsets.UTF_8)); } catch (IOException ignored) {}
        if (!p.waitFor(STORE_SECONDS, TimeUnit.SECONDS)) { p.destroyForcibly(); throw new IllegalStateException(cmd[0] + " did not answer (is the store locked?)"); }
        if (p.exitValue() != 0) throw new IllegalStateException(cmd[0] + " refused (exit " + p.exitValue() + ")");
        return new String(p.getInputStream().readAllBytes(), StandardCharsets.UTF_8).strip();
    }

    /** Windows DPAPI, for the current user: CryptProtectData or CryptUnprotectData. */
    static byte[] dpapi(String function, byte[] in) throws Exception {
        try (Arena a = Arena.ofConfined()) {
            Linker linker = Linker.nativeLinker();
            var ptr = ValueLayout.ADDRESS;
            MethodHandle crypt = linker.downcallHandle(SymbolLookup.libraryLookup("crypt32", a).findOrThrow(function),
                    FunctionDescriptor.of(ValueLayout.JAVA_INT, ptr, ptr, ptr, ptr, ptr, ValueLayout.JAVA_INT, ptr));
            MethodHandle free = linker.downcallHandle(SymbolLookup.libraryLookup("kernel32", a).findOrThrow("LocalFree"), FunctionDescriptor.of(ptr, ptr));
            MemorySegment none = MemorySegment.NULL, src = a.allocate(16, 8), dst = a.allocate(16, 8);   // DATA_BLOB {int size; byte* data}
            src.set(ValueLayout.JAVA_INT, 0, in.length);
            src.set(ptr, 8, a.allocateFrom(ValueLayout.JAVA_BYTE, in));
            int ok = (int) crypt.invokeExact(src, none, none, none, none, 1, dst);                       // 1: never open a window
            if (ok == 0) throw new IllegalStateException("Windows refused it");
            MemorySegment data = dst.get(ptr, 8);
            byte[] out = data.reinterpret(dst.get(ValueLayout.JAVA_INT, 0)).toArray(ValueLayout.JAVA_BYTE);
            MemorySegment freed = (MemorySegment) free.invokeExact(data);
            return out;
        } catch (Exception e) { throw e; }
        catch (Throwable t) { throw new IllegalStateException(t); }
    }

    /** The whole file or the one before it, never half: a lost key is a lost vault. */
    static void writeKey(Path keyFile, String text) throws Exception {
        Path tmp = keyFile.resolveSibling(keyFile.getFileName() + ".tmp");
        Files.writeString(tmp, text);
        restrict(tmp);
        try { Files.move(tmp, keyFile, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE); }
        catch (AtomicMoveNotSupportedException e) { Files.move(tmp, keyFile, StandardCopyOption.REPLACE_EXISTING); }
        restrict(keyFile);
    }

    // ── Filesystem helpers ────────────────────────────────────────────────────

    static void ensureDir() throws Exception {
        Files.createDirectories(VAULT_DIR);
        restrict(VAULT_DIR);
    }

    /** Best-effort owner-only permissions: 0600/0700 on POSIX, owner-only ACL on Windows. */
    static void restrict(Path p) {
        try {
            boolean dir = Files.isDirectory(p);
            Files.setPosixFilePermissions(p, PosixFilePermissions.fromString(dir ? "rwx------" : "rw-------"));
            return;
        } catch (UnsupportedOperationException ignored) {
        } catch (Exception ignored) {
            return;
        }
        try {
            AclFileAttributeView aclView = Files.getFileAttributeView(p, AclFileAttributeView.class);
            if (aclView == null) return;
            UserPrincipal owner = aclView.getOwner();
            Set<AclEntryFlag> flags = Files.isDirectory(p)
                    ? EnumSet.of(AclEntryFlag.FILE_INHERIT, AclEntryFlag.DIRECTORY_INHERIT)
                    : EnumSet.noneOf(AclEntryFlag.class);
            AclEntry entry = AclEntry.newBuilder()
                    .setType(AclEntryType.ALLOW)
                    .setPrincipal(owner)
                    .setPermissions(EnumSet.allOf(AclEntryPermission.class))
                    .setFlags(flags)
                    .build();
            aclView.setAcl(List.of(entry));
        } catch (Exception ignored) {}
    }
}
