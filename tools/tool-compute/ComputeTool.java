///usr/bin/env jbang "$0" "$@" ; exit $?
//JAVA 26+
//DEPS com.fasterxml.jackson.core:jackson-databind:2.17.2
//DEPS com.fasterxml.jackson.datatype:jackson-datatype-jsr310:2.17.2
//DEPS org.apache.commons:commons-csv:1.10.0
//DEPS org.apache.commons:commons-math3:3.6.1
//SOURCES ../../../../kernel/KernelEvent.java
//SOURCES ../../../../kernel/interceptors/plugin/PluginConfig.java
//SOURCES ../../../../kernel/interceptors/plugin/PluginBase.java
//SOURCES ../../helpers/Workspace.java
//SOURCES ../../helpers/JsonFile.java

import com.fasterxml.jackson.databind.JsonNode;
import java.io.*;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.time.*;
import java.time.format.DateTimeFormatter;
import java.util.*;
import java.util.concurrent.*;
import java.util.regex.*;

/**
 * ComputeTool — runs a short Java program an agent writes, for exact and deterministic work: a
 * calculation, statistics, reading a long file or a JSON/CSV and printing only what matters. The
 * data stays in files; only what the program prints comes back to the conversation.
 *
 * Capability: tool.compute
 *   input  code (a Java compact source: statements, or methods with void main()) or source (a
 *          workspace .java file with that code); inputs (workspace files the program reads with
 *          In.text/lines/json/csv); output (a workspace file that receives what it prints)
 *   result what the program printed (the first 4000 characters)
 *
 * How it runs: the code passes a gate (below), is compiled in this process (javac, no annotation
 * processing) and runs in a separate JVM — java.base only (--limit-modules), 256 MB, 30 s, an
 * empty environment (so no secret of the process environment), its own folder as working dir, the
 * inputs copied in (the workspace itself is never handed over). Libraries: only those of LIBS,
 * always on the classpath; a //DEPS line is accepted only when it names one of them.
 *
 * The gate is a text check, not an operating-system sandbox (Java has no SecurityManager any more): the
 * code may use computation (java.lang, java.util, java.math, java.time, java.text and the LIBS) and
 * In; it may not name files, network, processes, reflection, native access, class loading, the
 * environment or system properties. Each run is kept in logs/compute/<id> for 7 days (code, inputs,
 * output), then deleted.
 */
public class ComputeTool {

    static final String ID = "tool-compute";
    static int          TIMEOUT_S = 30;
    static final int    MAX_RESULT = 4000;
    static final int    MAX_STDOUT = 1024 * 1024;
    static final long   MAX_INPUTS = 50L * 1024 * 1024;
    static final Duration KEEP = Duration.ofDays(7);

    /** The libraries a program may use: //DEPS coordinate (group:artifact) → its packages. */
    static final Map<String, List<String>> LIBS = Map.of(
            "com.fasterxml.jackson.core:jackson-databind", List.of("com.fasterxml.jackson.databind", "com.fasterxml.jackson.core"),
            "org.apache.commons:commons-csv", List.of("org.apache.commons.csv"),
            "org.apache.commons:commons-math3", List.of("org.apache.commons.math3"));
    /** The jars of LIBS (and what they need) taken from this tool's own classpath. */
    static final List<String> JARS = List.of("jackson-databind-", "jackson-core-", "jackson-annotations-", "commons-csv-", "commons-math3-");

    /** The runs: logs/compute/ of this instance (MK8_LOGS_DIR, which an isolated instance or smoke sets). */
    static Path DIR = Optional.ofNullable(System.getenv("MK8_LOGS_DIR")).filter(v -> !v.isBlank())
            .map(v -> Path.of(v)).orElse(Workspace.PROJECT_ROOT.resolve("logs"))
            .resolve("compute").toAbsolutePath().normalize();
    static Path        SCRATCH  = Workspace.SCRATCH_ROOT;
    static Set<String> ISOLATED = Set.of();

    public static void main(String[] args) throws Exception {
        System.out.println("[TOOL-COMPUTE] Starting. Workspace: " + Workspace.ROOT + " · runs: " + DIR);
        ISOLATED = Workspace.isolatedAgents(PluginConfig.load("plugin.json").raw());
        PluginBase.run("plugin.json", KernelEvent.DEFAULT_SOCKET, ComputeTool::handle);
    }

    static void handle(String json, OutputStream out) throws Exception {
        KernelEvent event = KernelEvent.MAPPER.readValue(json, KernelEvent.class);
        if (!"capability.tool.compute".equals(event.type())) return;
        try {
            JsonNode payload = KernelEvent.MAPPER.readTree(event.payload());
            REQUEST.set(payload);                                          // its area: whose workspace (Workspace.locate)
            JsonNode input = payload.has("input") ? payload.get("input") : KernelEvent.MAPPER.createObjectNode();
            String caller = Workspace.caller(payload, event);
            String result = compute(input, caller != null && ISOLATED.contains(caller) ? caller : null);
            PluginBase.publish(KernelEvent.withCorrelation("capability.result",
                    KernelEvent.MAPPER.writeValueAsString(Map.of("result", result)), ID,
                    event.correlationId(), event.sessionId()), out);
        } catch (Exception e) {
            PluginBase.publish(KernelEvent.withCorrelation("capability.error",
                    KernelEvent.MAPPER.writeValueAsString(Map.of("reason", String.valueOf(e.getMessage()))), ID,
                    event.correlationId(), event.sessionId()), out);
            log("ERROR: " + firstLine(e.getMessage()));
        } finally {
            REQUEST.remove();
        }
    }

    /** The payload of the request being handled (null: none — the workspace itself). */
    static final ThreadLocal<JsonNode> REQUEST = new ThreadLocal<>();

    /** The folder a path lives in for the request (its area's) and the path within it. */
    record At(Path root, Path scratch, String path) {}

    static At at(String agent, String path) {
        Workspace.Where w = Workspace.locate(REQUEST.get(), path);
        Path root = w.root().toAbsolutePath().normalize();
        Path scratch = agent == null ? null : root.equals(Workspace.ROOT.toAbsolutePath().normalize()) ? scratchOf(agent)
                : scratchOf(agent).resolve("@" + w.area()).normalize();
        return new At(root, scratch, w.path());
    }

    // ── One run ───────────────────────────────────────────────────────────────

    /** Checks, compiles and runs the program of {@code in}; the result is what it printed. */
    static String compute(JsonNode in, String agent) throws Exception {
        String code = in.path("code").asText("");
        String source = in.path("source").asText("").strip();
        if (code.isBlank() == source.isEmpty())
            throw new IllegalArgumentException("give either 'code' (the program) or 'source' (a workspace .java file), not both");
        if (!source.isEmpty()) {
            Path src = visible(agent, source);
            if (!Files.isRegularFile(src)) throw new IllegalArgumentException("file not found in the workspace: " + source);
            code = Files.readString(src);
        }
        String program = program(code);
        gate(program);

        prune();
        Path job = newJob();
        Files.writeString(job.resolve("Main.java"), program);
        Files.writeString(job.resolve("In.java"), IN);
        copyInputs(in.path("inputs"), agent, job.resolve("in"));

        compile(job);
        Run run = run(job);
        Files.write(job.resolve("output.txt"), run.stdout());
        String printed = new String(run.stdout(), StandardCharsets.UTF_8);
        log(job.getFileName() + ": exit " + run.exit() + ", " + run.stdout().length + " bytes" + (run.timedOut() ? ", timed out" : ""));
        if (run.timedOut())
            throw new IllegalStateException("timed out after " + TIMEOUT_S + " s (a loop that does not end, or too much work?)"
                    + (printed.isEmpty() ? "" : "\nprinted before:\n" + cap(printed)));
        if (run.exit() != 0)
            throw new IllegalStateException("runtime error (exit " + run.exit() + "):\n" + tail(run.stderr(), 15)
                    + (printed.isEmpty() ? "" : "\nprinted before:\n" + cap(printed)));

        String output = in.path("output").asText("").strip();
        String saved = "";
        if (!output.isEmpty()) {
            At o = at(agent, output);
            output = o.path();
            Path target = within(agent == null ? o.root() : o.scratch(), rel(output));
            JsonFile.Checked file = JsonFile.check(output, printed);
            Workspace.writeAtomic(target, file.text());
            saved = "saved what it printed to " + rel(output) + " (" + Math.max(1, run.stdout().length / 1024) + " KB)"
                    + (agent != null ? " in your scratch (scratch/" + agent + ")" : "") + (file.note().isEmpty() ? "" : ". " + file.note()) + "\n";
        }
        if (printed.isBlank()) return saved + "(the program printed nothing: print the result with IO.println)";
        return saved + cap(printed) + (run.truncated() ? "\n[output stopped at 1 MB]" : "");
    }

    /** The program as compiled: statements without a main method are wrapped in void main(). */
    static String program(String code) {
        String c = code.replace("\r\n", "\n").strip();
        if (MAIN.matcher(strip(c)).find()) return c + "\n";
        StringBuilder head = new StringBuilder(), body = new StringBuilder();
        for (String line : c.split("\n", -1)) {
            String t = line.strip();
            if (body.isEmpty() && (t.startsWith("import ") || t.startsWith("//DEPS") || t.isEmpty())) head.append(line).append('\n');
            else body.append("    ").append(line).append('\n');
        }
        return head + "void main() throws Exception {\n" + body + "}\n";
    }
    static final Pattern MAIN = Pattern.compile("\\bvoid\\s+main\\s*\\(");

    // ── The gate ──────────────────────────────────────────────────────────────

    /** Identifiers a program may not use: files, network, processes, reflection, native, loading, environment. */
    static final Set<String> BANNED = Set.of(
            "Path", "Paths", "Files", "FileSystem", "FileSystems", "RandomAccessFile", "PrintWriter", "PrintStream",
            "Formatter", "Scanner", "Console", "ZipFile", "JarFile", "Preferences", "ObjectInputStream", "ObjectOutputStream",
            "URL", "URI", "toURL", "URLConnection", "HttpClient", "HttpRequest", "InetAddress", "Selector",
            "Runtime", "ProcessBuilder", "Process", "ProcessHandle",
            "Class", "forName", "getMethod", "getMethods", "getField", "getFields", "getConstructor", "getConstructors",
            "getRecordComponents", "newInstance", "setAccessible", "invoke", "invokeExact", "MethodHandles", "MethodHandle",
            "VarHandle", "Lookup", "Proxy", "getModule", "Module", "ModuleLayer", "ServiceLoader", "StackWalker",
            "TypeFactory", "constructFromCanonical", "constructType", "findClass", "defaultTyping", "activateDefaultTyping",
            "enableDefaultTyping",
            "getenv", "getProperty", "getProperties", "setProperty", "clearProperty", "setOut", "setErr", "setIn",
            "loadLibrary", "mapLibraryName", "Linker", "Arena", "MemorySegment", "SymbolLookup", "Unsafe",
            "ScriptEngine", "ScriptEngineManager", "ToolProvider", "JavaCompiler", "JShell", "Instrumentation",
            "Thread", "ThreadFactory", "ExecutorService", "Executors", "ForkJoinPool", "Timer", "Cleaner",
            "getResource", "getResources", "getResourceAsStream", "getProtectionDomain", "NetworkInterface", "KeyStore",
            "LambdaMetafactory", "ConstantBootstraps", "MethodType", "addMixIn", "registerSubtypes");
    /** Identifier families: anything named File…, …Socket…, …Channel…, …ClassLoader…, getDeclared… */
    static final Pattern BANNED_FAMILY = Pattern.compile("File.*|.*Socket.*|.*Channel.*|.*ClassLoader.*|getDeclared.*|Http.*"
            + "|.*[Dd]efaultTyping.*|.*TypeInfo.*|.*TypeResolver.*|.*TypeIdResolver.*|.*TypeValidator.*");
    /** System.load / Runtime-like static calls written without a banned name. */
    static final Pattern SYSTEM_LOAD = Pattern.compile("\\bSystem\\s*\\.\\s*(load|exit|gc|console)\\b");
    /** Packages a program may name (import or fully qualified). */
    static final List<String> PACKAGES = new ArrayList<>(List.of("java.lang", "java.util", "java.math", "java.time", "java.text"));
    static { LIBS.values().forEach(PACKAGES::addAll); }
    static final List<String> PACKAGES_BANNED = List.of("java.lang.reflect", "java.lang.invoke", "java.lang.foreign",
            "java.lang.instrument", "java.lang.management", "java.lang.module", "java.lang.ref", "java.lang.runtime",
            "java.util.prefs", "java.util.logging", "java.util.zip", "java.util.jar", "java.util.spi", "java.util.concurrent",
            "com.fasterxml.jackson.databind.annotation", "com.fasterxml.jackson.databind.jsontype", "com.fasterxml.jackson.databind.cfg",
            "com.fasterxml.jackson.databind.introspect", "com.fasterxml.jackson.databind.deser", "com.fasterxml.jackson.databind.ser",
            "com.fasterxml.jackson.databind.module", "com.fasterxml.jackson.databind.ext");
    static final Set<String> ROOTS = Set.of("java", "javax", "jdk", "sun", "com", "org", "net", "io", "jakarta");
    static final Pattern DIRECTIVE = Pattern.compile("(?m)^\\s*//([A-Z]+)\\b(.*)$");
    static final Pattern IDENT = Pattern.compile("[A-Za-z_$][A-Za-z0-9_$]*");
    static final Pattern DOTTED = Pattern.compile("(?<![\\w$.])([a-z][a-z0-9_]*(?:\\s*\\.\\s*[A-Za-z_$][\\w$]*)+)");

    /** Refuses a program that reaches beyond computation; the message says what and what is allowed. */
    static void gate(String program) {
        program = unicode(program);                              // javac decodes unicode escapes first: so does the gate
        Matcher d = DIRECTIVE.matcher(program);
        while (d.find()) {
            if (!d.group(1).equals("DEPS")) throw refused("//" + d.group(1) + " is not allowed (only //DEPS of an allowed library)");
            for (String dep : d.group(2).strip().split("\\s+")) {
                String[] p = dep.split(":");
                if (p.length < 2 || !LIBS.containsKey(p[0] + ":" + p[1]))
                    throw refused("library not allowed: " + dep + ". Allowed: " + String.join(", ", LIBS.keySet())
                            + " (any other library: ask the creator to add it to the compute tool's list)");
            }
        }
        String code = strip(program);
        if (Pattern.compile("\\bimport\\s+module\\b").matcher(code).find()) throw refused("'import module' is not allowed");
        Matcher q = DOTTED.matcher(code);
        while (q.find()) {
            String name = q.group(1).replaceAll("\\s", "");
            if (!ROOTS.contains(name.substring(0, name.indexOf('.')))) continue;     // a variable: list.stream()
            boolean allowed = PACKAGES.stream().anyMatch(p -> name.equals(p) || name.startsWith(p + "."))
                    && PACKAGES_BANNED.stream().noneMatch(p -> name.equals(p) || name.startsWith(p + "."));
            if (!allowed) throw refused("package not allowed: " + name);
        }
        Matcher m = IDENT.matcher(code);
        while (m.find()) {
            String id = m.group();
            if (BANNED.contains(id) || BANNED_FAMILY.matcher(id).matches()) throw refused("'" + id + "' is not allowed");
        }
        Matcher s = SYSTEM_LOAD.matcher(code);
        if (s.find()) throw refused("System." + s.group(1) + " is not allowed");
    }

    static final Pattern UNICODE = Pattern.compile("\\\\u+([0-9a-fA-F]{4})");

    /** Unicode escapes decoded, as javac does before reading the code. */
    static String unicode(String src) {
        return UNICODE.matcher(src)
                .replaceAll(r -> Matcher.quoteReplacement(String.valueOf((char) Integer.parseInt(r.group(1), 16))));
    }

    static SecurityException refused(String why) {
        return new SecurityException("refused: " + why + ". The program may only compute: java.lang, java.util, "
                + "java.math, java.time, java.text, the libraries " + String.join(", ", LIBS.keySet())
                + ", and In (In.text/lines/json/csv(\"file\") for the inputs) — no files, network, processes or reflection.");
    }

    /** The code without comments and without the contents of string, text-block and char literals. */
    static String strip(String src) {
        StringBuilder b = new StringBuilder(src.length());
        int i = 0, n = src.length();
        while (i < n) {
            char c = src.charAt(i);
            if (src.startsWith("//", i)) { while (i < n && src.charAt(i) != '\n') i++; }
            else if (src.startsWith("/*", i)) { int e = src.indexOf("*/", i + 2); i = e < 0 ? n : e + 2; b.append(' '); }
            else if (src.startsWith("\"\"\"", i)) { int e = src.indexOf("\"\"\"", i + 3); while (e > 0 && src.charAt(e - 1) == '\\') e = src.indexOf("\"\"\"", e + 1); i = e < 0 ? n : e + 3; b.append("\"\""); }
            else if (c == '"' || c == '\'') {
                int j = i + 1;
                while (j < n && src.charAt(j) != c && src.charAt(j) != '\n') j += src.charAt(j) == '\\' ? 2 : 1;
                i = j + 1; b.append(c).append(c);
            }
            else { b.append(c); i++; }
        }
        return b.toString();
    }

    // ── Compile and run ───────────────────────────────────────────────────────

    static void compile(Path job) throws Exception {
        var javac = javax.tools.ToolProvider.getSystemJavaCompiler();
        if (javac == null) throw new IllegalStateException("no Java compiler in this JVM (a JDK is needed, not a JRE)");
        Files.createDirectories(job.resolve("classes"));
        ByteArrayOutputStream errors = new ByteArrayOutputStream();
        int rc = javac.run(null, errors, errors, "-proc:none", "-nowarn", "-encoding", "UTF-8",
                "-cp", classpath(), "-d", job.resolve("classes").toString(),
                job.resolve("Main.java").toString(), job.resolve("In.java").toString());
        if (rc != 0) {
            String msg = errors.toString(StandardCharsets.UTF_8).replace(job.toString() + File.separator, "").replace(job.toString(), "");
            throw new IllegalArgumentException("compile error:\n" + head(msg, 20));
        }
    }

    record Run(int exit, byte[] stdout, String stderr, boolean timedOut, boolean truncated) {}

    static Run run(Path job) throws Exception {
        Path java = Path.of(System.getProperty("java.home"), "bin", isWindows() ? "java.exe" : "java");
        Path tmp = Files.createDirectories(job.resolve("tmp"));
        ProcessBuilder pb = new ProcessBuilder(java.toString(), "--limit-modules", "java.base", "-Xmx256m", "-Xss4m",
                "-XX:+UseSerialGC", "-Xshare:auto", "-Dfile.encoding=UTF-8", "-Dstdout.encoding=UTF-8",
                "-Djava.io.tmpdir=" + tmp, "-cp", job.resolve("classes") + File.pathSeparator + classpath(), "Main")
                .directory(job.toFile());
        Map<String, String> env = pb.environment();
        String systemRoot = env.get("SystemRoot");
        env.clear();                                              // no secret of this process reaches the program
        if (systemRoot != null) env.put("SystemRoot", systemRoot);
        pb.redirectInput(ProcessBuilder.Redirect.from(isWindows() ? new File("NUL") : new File("/dev/null")));
        Process p = pb.start();
        var out = CompletableFuture.supplyAsync(() -> drain(p.getInputStream(), MAX_STDOUT));
        var err = CompletableFuture.supplyAsync(() -> drain(p.getErrorStream(), 64 * 1024));
        boolean done = p.waitFor(TIMEOUT_S, TimeUnit.SECONDS);
        if (!done) { p.descendants().forEach(ProcessHandle::destroyForcibly); p.destroyForcibly(); p.waitFor(5, TimeUnit.SECONDS); }
        byte[] stdout = out.get(5, TimeUnit.SECONDS);
        String stderr = new String(err.get(5, TimeUnit.SECONDS), StandardCharsets.UTF_8)
                .replace(job.toString() + File.separator, "");
        boolean truncated = stdout.length > MAX_STDOUT;
        if (truncated) stdout = Arrays.copyOf(stdout, MAX_STDOUT);
        return new Run(done ? p.exitValue() : -1, stdout, stderr, !done, truncated);
    }

    /** Reads a stream to its end, keeping at most max+1 bytes (the +1 tells that more came). */
    static byte[] drain(InputStream in, int max) {
        ByteArrayOutputStream b = new ByteArrayOutputStream();
        byte[] buf = new byte[8192];
        try (in) {
            for (int r; (r = in.read(buf)) > 0; )
                if (b.size() <= max) b.write(buf, 0, Math.min(r, max + 1 - b.size()));
        } catch (IOException ignored) {}
        return b.toByteArray();
    }

    static String classpath() {
        List<String> jars = new ArrayList<>();
        for (String e : System.getProperty("java.class.path", "").split(File.pathSeparator)) {
            String f = Path.of(e).getFileName() == null ? "" : Path.of(e).getFileName().toString();
            if (f.endsWith(".jar") && JARS.stream().anyMatch(f::startsWith)) jars.add(e);
        }
        if (jars.size() < JARS.size()) throw new IllegalStateException("the compute libraries are missing from the classpath: " + jars);
        return String.join(File.pathSeparator, jars);
    }

    // ── The run folder ────────────────────────────────────────────────────────

    static Path newJob() throws IOException {
        String id = LocalDateTime.now().format(DateTimeFormatter.ofPattern("yyyyMMdd-HHmmss"))
                + "-" + HexFormat.of().toHexDigits(new Random().nextInt()).substring(0, 6);
        return Files.createDirectories(DIR.resolve(id));
    }

    /** Copies the inputs into the run's in/ folder, under the same relative names. */
    static void copyInputs(JsonNode inputs, String agent, Path into) throws IOException {
        Files.createDirectories(into);
        if (inputs.isMissingNode() || inputs.isNull()) return;
        List<String> names = new ArrayList<>();
        if (inputs.isTextual()) names.addAll(List.of(inputs.asText().split("\\s*,\\s*")));
        else inputs.forEach(n -> names.add(n.asText()));
        long total = 0;
        for (String name : names) {
            if (name.isBlank()) continue;
            Path src = visible(agent, name);
            if (!Files.isRegularFile(src)) throw new IllegalArgumentException("input not found in the workspace: " + name);
            total += Files.size(src);
            if (total > MAX_INPUTS) throw new IllegalArgumentException("the inputs are larger than 50 MB");
            Path dest = within(into, rel(name));
            Files.createDirectories(dest.getParent());
            Files.copy(src, dest, StandardCopyOption.REPLACE_EXISTING);
        }
    }

    /** Deletes the runs older than KEEP. */
    static void prune() {
        if (!Files.isDirectory(DIR)) return;
        Instant limit = Instant.now().minus(KEEP);
        try (var runs = Files.list(DIR)) {
            for (Path r : runs.toList())
                if (Files.isDirectory(r) && Files.getLastModifiedTime(r).toInstant().isBefore(limit)) deleteTree(r);
        } catch (IOException e) {
            log("prune: " + e.getMessage());
        }
    }

    static void deleteTree(Path root) throws IOException {
        try (var w = Files.walk(root)) {
            for (Path p : w.sorted(Comparator.reverseOrder()).toList()) Files.deleteIfExists(p);
        }
    }

    // ── Paths (as the render and filesystem tools) ────────────────────────────

    static String rel(String path) {
        String r = path.replace('\\', '/').strip();
        return r.startsWith("workspace/") ? r.substring("workspace/".length()) : r;
    }

    static Path within(Path root, String rel) {
        Path p = Path.of(rel);
        if (p.isAbsolute() || rel.startsWith("/")) throw new SecurityException("use a path relative to the workspace: " + rel);
        Path abs = root.resolve(p).normalize();
        if (!abs.startsWith(root) || abs.equals(root)) throw new SecurityException("outside the workspace: " + rel);
        return abs;
    }

    static Path scratchOf(String agent) {
        if (!Workspace.AGENT_ID.matcher(agent).matches()) throw new IllegalArgumentException("invalid agent id: " + agent);
        return SCRATCH.resolve(agent).normalize();
    }

    /** The file an agent sees: an isolated agent's own scratch copy first, else the owner's workspace. */
    static Path visible(String agent, String path) {
        At a = at(agent, path);
        Path owners = within(a.root(), rel(a.path()));
        if (agent == null) return owners;
        Path own = within(a.scratch(), rel(a.path()));
        return Files.exists(own) ? own : owners;
    }

    // ── Text ──────────────────────────────────────────────────────────────────

    static String cap(String s) { return s.length() <= MAX_RESULT ? s.strip() : s.substring(0, MAX_RESULT) + "\n[… " + (s.length() - MAX_RESULT) + " more characters: print less, or give output to save it all to a file]"; }
    static String head(String s, int lines) { return s.lines().limit(lines).reduce((a, b) -> a + "\n" + b).orElse("").strip(); }
    static String tail(String s, int lines) { List<String> l = s.lines().toList(); return String.join("\n", l.subList(Math.max(0, l.size() - lines), l.size())).strip(); }
    static String firstLine(String s) { return s == null ? "null" : s.lines().findFirst().orElse(""); }
    static boolean isWindows() { return System.getProperty("os.name", "").toLowerCase(Locale.ROOT).contains("win"); }
    static void log(String msg) { System.out.println("[TOOL-COMPUTE] " + msg); }

    // ── In: what the program uses to read its inputs ──────────────────────────

    /** Compiled with every program; it reads only the run's in/ folder (the inputs copied there). */
    static final String IN = """
            import com.fasterxml.jackson.databind.JsonNode;
            import com.fasterxml.jackson.databind.ObjectMapper;
            import java.io.IOException;
            import java.io.Reader;
            import java.io.StringReader;
            import java.nio.file.Files;
            import java.nio.file.Path;
            import java.util.ArrayList;
            import java.util.LinkedHashMap;
            import java.util.List;
            import java.util.Map;
            import org.apache.commons.csv.CSVFormat;
            import org.apache.commons.csv.CSVRecord;

            /** The inputs of this run (the workspace files named in 'inputs'), read-only. */
            public final class In {
                private In() {}
                private static final Path DIR = Path.of("in").toAbsolutePath().normalize();
                public static final ObjectMapper JSON = new ObjectMapper();

                private static Path file(String name) {
                    String r = name.replace('\\\\', '/').strip();
                    if (r.startsWith("workspace/")) r = r.substring(10);
                    Path p = DIR.resolve(r).normalize();
                    if (!p.startsWith(DIR) || !Files.isRegularFile(p))
                        throw new IllegalArgumentException("not an input of this run: " + name + " (inputs: " + names() + ")");
                    return p;
                }

                /** The whole file as text. */
                public static String text(String name) {
                    try { return Files.readString(file(name)); } catch (IOException e) { throw new RuntimeException(e); }
                }

                /** The file's lines. */
                public static List<String> lines(String name) { return text(name).lines().toList(); }

                /** The file parsed as JSON (Jackson). */
                public static JsonNode json(String name) {
                    try { return JSON.readTree(text(name)); } catch (IOException e) { throw new RuntimeException(e); }
                }

                /** The file as CSV with a header line: one map (column → value) per row; ';' or ',' detected. */
                public static List<Map<String, String>> csv(String name) {
                    String t = text(name);
                    String first = t.lines().findFirst().orElse("");
                    char sep = first.chars().filter(c -> c == ';').count() > first.chars().filter(c -> c == ',').count() ? ';' : ',';
                    try {
                        var rows = new ArrayList<Map<String, String>>();
                        for (CSVRecord r : CSVFormat.DEFAULT.builder().setDelimiter(sep).setHeader().setSkipHeaderRecord(true)
                                .setIgnoreSurroundingSpaces(true).build().parse(new StringReader(t)))
                            rows.add(new LinkedHashMap<>(r.toMap()));
                        return rows;
                    } catch (IOException e) { throw new RuntimeException(e); }
                }

                /** A reader of the file (for commons-csv or Jackson streaming). */
                public static Reader reader(String name) { return new StringReader(text(name)); }

                /** The inputs' names. */
                public static List<String> names() {
                    try (var w = Files.walk(DIR)) {
                        return w.filter(Files::isRegularFile).map(p -> DIR.relativize(p).toString().replace('\\\\', '/')).sorted().toList();
                    } catch (IOException e) { return List.of(); }
                }
            }
            """;
}
