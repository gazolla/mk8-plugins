// Shared helper — a real kernel of its own, to try something away from the running system (the plugin
// installer's smoke gate, the trial of a skill). No JBang header (not an entry point). Depends on
// KernelEvent, KernelClient and the kernel's Jbang, ProcessTree and KernelSocket.

import com.fasterxml.jackson.databind.JsonNode;
import java.nio.file.*;
import java.util.*;
import java.util.function.BiConsumer;
import java.util.function.Consumer;

/**
 * IsolatedKernel — a kernel on a private socket, with its files in a temporary folder. close() stops it
 * with everything started from it, and removes the folder.
 */
final class IsolatedKernel implements AutoCloseable {

    final Path dir, socket;
    private final List<ProcessHandle> started = new ArrayList<>();

    private IsolatedKernel(Path dir) { this.dir = dir; this.socket = dir.resolve("k.sock"); }

    /**
     * Starts the kernel of the MK8 in {@code mk8Root} over the plugins in {@code scan}; {@code env} gets the
     * temporary folder and changes the environment the kernel would inherit, from which its plugins get theirs.
     */
    static IsolatedKernel start(Path mk8Root, Path scan, long timeoutMs, BiConsumer<Path, Map<String, String>> env, String... interceptors) throws Exception {
        var k = new IsolatedKernel(Files.createTempDirectory("mk8-smoke-"));
        try {
            List<String> cmd = new ArrayList<>(List.of("jbang", mk8Root.resolve("kernel/Kernel.java").toString(),
                    "--socket=" + k.socket, "--scan=" + scan, "--logs=" + k.dir, "--log-level=WARN"));
            cmd.addAll(List.of(interceptors));
            k.launch("kernel", mk8Root.resolve("kernel"), vars -> {
                env.accept(k.dir, vars);
                vars.put("MK8_SOCKET", k.socket.toString());         // or what it starts would look for the running system
            }, cmd.toArray(String[]::new));
            if (!KernelSocket.awaitAlive(k.socket, timeoutMs))
                throw new IllegalStateException("isolated kernel did not start\n" + k.tail("kernel"));
            return k;
        } catch (Exception e) { k.close(); throw e; }
    }

    /** Starts a process whose output goes to {@code <name>.log}, and that close() will stop. */
    Process launch(String name, Path in, Consumer<Map<String, String>> env, String... command) throws Exception {
        var pb = new ProcessBuilder(Jbang.cmd(command)).directory(in.toFile())
                .redirectErrorStream(true).redirectOutput(dir.resolve(name + ".log").toFile());
        env.accept(pb.environment());
        Process p = pb.start();
        started.addFirst(p.toHandle());
        return p;
    }

    /** What exists on the kernel at {@code socket}: [{capability, provider, live, type, inputSchema…}]; null: no answer. */
    static JsonNode catalog(Path socket, long timeoutMs) throws Exception {
        KernelClient.Reply r = KernelClient.invoke(socket, "system.capability.list", Map.of(), timeoutMs);
        return r == null || !r.ok() ? null
                : KernelEvent.MAPPER.readTree(KernelEvent.MAPPER.readTree(r.payload()).path("result").asText("[]"));
    }

    /** The end of a log, to tell why something did not start. */
    String tail(String name) {
        try {
            String s = new String(Files.readAllBytes(dir.resolve(name + ".log")));
            return "--- output ---\n" + (s.length() <= 1500 ? s : "…" + s.substring(s.length() - 1500));
        } catch (Exception e) { return ""; }
    }

    @Override public void close() {
        ProcessTree.stopAll(started, 3_000);
        for (int attempt = 0; attempt < 6 && Files.exists(dir); attempt++) {
            try {
                if (attempt > 0) Thread.sleep(150);          // Windows may hold the killed child's files briefly
                try (var walk = Files.walk(dir)) {
                    walk.sorted(Comparator.reverseOrder()).forEach(p -> { try { Files.deleteIfExists(p); } catch (Exception ignored) {} });
                }
            } catch (InterruptedException e) { Thread.currentThread().interrupt(); return; }
            catch (Exception ignored) {}
        }
    }
}
