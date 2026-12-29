///usr/bin/env jbang "$0" "$@" ; exit $?
//JAVA 26+
//DEPS com.fasterxml.jackson.core:jackson-databind:2.17.2
//SOURCES ../scripts/Stage.java

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;

import java.nio.file.*;
import java.util.*;
import java.util.regex.*;

/**
 * EnvDeclarationTests — a plugin declares every variable it reads, in "envFrom" or "secrets".
 *
 * Reads are the "MK8_…" names, the getenv("…") and cfgStr(…, "…") ones and a channel's allow-list in the code the kernel starts: the launch file and all it takes with
 * //SOURCES, shared helpers included. What the platform's own code reads or gives (the socket, the
 * logs, the workspace…) belongs to the platform and needs no declaration; that list comes from the
 * MK8 checkout, not from here, and so does the list of basic system variables (PATH…).
 * Also: shared/PqTls.java is the same file as the platform's, and the agents whose work takes long
 * carry the tag "background", so the chat stays free while they work.
 *
 * Usage: jbang tests/EnvDeclarationTests.java [--mk8 <path>]
 */
public class EnvDeclarationTests {

    static final ObjectMapper JSON = new ObjectMapper();
    static final Pattern NAME    = Pattern.compile("\"(MK8_[A-Z0-9_]+)\"");
    static final Pattern CALL    = Pattern.compile("(?:getenv|cfgStr)\\((?:[^;\"]|\"[a-z][^\"]*\")*?\"([A-Z][A-Z0-9_]{2,})\"");
    static final Pattern BASIC   = Pattern.compile("(?s)BASE_ENV = Set\\.of\\((.*?)\\);");
    static final Pattern GIVEN   = Pattern.compile("put\\(\"(MK8_[A-Z0-9_]+)\"");
    static final Pattern SOURCES = Pattern.compile("(?m)^//SOURCES\\s+(\\S+)");

    static final Set<String> LONG_WORK = Set.of("creator", "researcher", "troubleshooter", "writer");

    static Path repo, mk8;

    public static void main(String[] args) throws Exception {
        repo = Stage.resolveRepoRoot();
        mk8 = Stage.resolveMk8Root(repo, Stage.flagValue(args, "--mk8"));
        Set<String> platform = platformNames();
        System.out.println("[ENV] given by the platform: " + String.join(", ", platform));

        int plugins = 0;
        List<String> problems = new ArrayList<>();
        for (String bucket : List.of("agents", "system", "tools")) {
            List<Path> dirs;
            try (var s = Files.list(repo.resolve(bucket))) { dirs = s.filter(d -> Files.isRegularFile(d.resolve("plugin.json"))).sorted().toList(); }
            for (Path dir : dirs) { plugins++; problems.addAll(problems(dir, platform)); }
        }
        Path core = mk8.resolve("helpers/PqTls.java"), ours = repo.resolve("shared/PqTls.java");
        if (Files.isRegularFile(core) && !Files.readAllLines(core).equals(Files.readAllLines(ours)))
            problems.add("shared/PqTls.java is not the same as MK8's helpers/PqTls.java: change both together");
        for (String id : new TreeSet<>(LONG_WORK))
            for (JsonNode c : JSON.readTree(repo.resolve("agents").resolve(id).resolve("plugin.json").toFile()).path("capabilities"))
                if (!c.path("tags").toString().contains("\"background\""))
                    problems.add(id + ": " + c.path("name").asText() + " takes long and is not tagged \"background\": the owner's next message waits for it");
        problems.forEach(p -> System.out.println("  FAIL  " + p));
        System.out.println("[ENV] " + plugins + " plugins, " + problems.size() + " problem(s)");
        if (plugins == 0 || !problems.isEmpty()) System.exit(1);
    }

    static List<String> problems(Path dir, Set<String> platform) throws Exception {
        JsonNode m = JSON.readTree(dir.resolve("plugin.json").toFile());
        String id = m.path("id").asText();
        Set<String> read = new TreeSet<>();
        for (JsonNode c : m.path("launch").path("command"))
            if (c.asText().endsWith(".java") && dir.resolve(c.asText()).normalize().startsWith(dir))   // an agent runs the platform's Agent.java
                for (Path f : closure(dir, dir.resolve(c.asText()))) {
                    read.addAll(names(NAME, f));
                    read.addAll(names(CALL, f));
                    if (f.startsWith(dir) && Files.readString(f).contains("allowListEnv(pluginId)"))      // shared/Channel.java's rule
                        read.add(id.toUpperCase(Locale.ROOT).replaceAll("[^A-Z0-9]", "_") + "_ALLOWED_USERS");
                }

        List<String> out = new ArrayList<>();
        try (var s = Files.walk(dir)) {
            for (Path f : s.filter(p -> p.toString().endsWith(".java")).sorted().toList()) {
                if (Files.readString(f).contains("scheduleAtFixedRate("))
                    out.add(id + " (" + dir.relativize(f) + ") uses scheduleAtFixedRate — use scheduleWithFixedDelay to avoid post-sleep bursts");
            }
        }

        Set<String> envFrom = new TreeSet<>(), declared = new TreeSet<>();
        m.path("envFrom").forEach(v -> envFrom.add(v.asText()));
        declared.addAll(envFrom);
        m.path("secrets").forEach(s -> declared.add(s.path("key").asText()));

        for (String n : read)
            if (!platform.contains(n) && !declared.contains(n)) out.add(id + " reads " + n + " and does not declare it");
        for (String n : envFrom) {
            if (n.startsWith("MK8_") && !read.contains(n)) out.add(id + " declares " + n + " and does not read it");
            if (m.path("envMeta").path(n).path("prompt").asText("").isBlank()) out.add(id + ": envMeta says nothing about " + n);
        }
        return out;
    }

    /** The names the platform's plugin-side code reads, and those the kernel gives. */
    static Set<String> platformNames() throws Exception {
        Set<String> out = new TreeSet<>();
        Path list = mk8.resolve("kernel/interceptors/plugin/plugin-env.json");      // MK8 1.0.6 on: the kernel's own lists
        if (Files.isRegularFile(list)) {
            for (JsonNode names : JSON.readTree(list.toFile())) if (names.isArray()) names.forEach(n -> out.add(n.asText()));
            return out;
        }
        for (String d : List.of("agent", "launcher/template/helpers"))
            try (var s = Files.list(mk8.resolve(d))) {
                for (Path f : s.filter(p -> p.toString().endsWith(".java")).toList()) out.addAll(names(NAME, f));
            }
        out.addAll(names(NAME, mk8.resolve("kernel/KernelSocket.java")));
        Matcher basic = BASIC.matcher(Files.readString(mk8.resolve("kernel/interceptors/plugin/PluginInterceptor.java")));
        if (!basic.find()) throw new IllegalStateException("the kernel's list of basic variables was not found");
        for (String n : basic.group(1).split("[\\s,\"]+")) if (!n.isBlank()) out.add(n);
        out.addAll(names(GIVEN, mk8.resolve("kernel/interceptors/plugin/PluginInterceptor.java")));
        return out;
    }

    /** A source file and all it takes with //SOURCES that lives in this repository. */
    static Set<Path> closure(Path dir, Path first) throws Exception {
        Set<Path> seen = new LinkedHashSet<>();
        Deque<Path> todo = new ArrayDeque<>(List.of(first.normalize()));
        while (!todo.isEmpty()) {
            Path f = todo.pop();
            if (!seen.add(f)) continue;
            Matcher s = SOURCES.matcher(Files.readString(f));
            while (s.find()) {
                Path local = f.resolveSibling(s.group(1)).normalize();
                Path shared = repo.resolve("shared").resolve(Path.of(s.group(1)).getFileName().toString());   // helpers/ of a staged app
                if (local.startsWith(dir) && Files.isRegularFile(local)) todo.push(local);
                else if (s.group(1).contains("helpers/") && Files.isRegularFile(shared)) todo.push(shared);
                // anything else is the platform's
            }
        }
        return seen;
    }

    static Set<String> names(Pattern p, Path file) throws Exception {
        Set<String> out = new TreeSet<>();
        Matcher m = p.matcher(Files.readString(file));
        while (m.find()) out.add(m.group(1));
        return out;
    }
}
