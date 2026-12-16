// Shared staging utility for mk8-plugins scripts. Pure JDK — no MK8 //SOURCES required.

import java.io.*;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.util.*;

final class Stage {

    private static final boolean WINDOWS = System.getProperty("os.name", "").toLowerCase(Locale.ROOT).contains("win");
    private static final List<String> BUCKETS = List.of("tools", "system", "agents");

    private Stage() {}

    static Path resolveRepoRoot() {
        Path cwd = Path.of(System.getProperty("user.dir")).toAbsolutePath().normalize();
        for (Path p = cwd; p != null; p = p.getParent()) {
            if (Files.isDirectory(p.resolve("shared")) && Files.isDirectory(p.resolve("tools"))
                    && Files.isDirectory(p.resolve("scripts"))) {
                return p;
            }
        }
        throw new IllegalStateException("Run from inside the mk8-plugins repository (could not find shared/, tools/, scripts/ above " + cwd + ")");
    }

    static Path resolveMk8Root(Path repoRoot, String explicit) {
        List<Path> candidates = new ArrayList<>();
        if (explicit != null && !explicit.isBlank()) candidates.add(Path.of(explicit));
        String env = System.getenv("MK8_ROOT");
        if (env != null && !env.isBlank()) candidates.add(Path.of(env));
        candidates.add(repoRoot.getParent().resolve("MK8"));
        candidates.add(Path.of(System.getProperty("user.home"), ".mk8", "platform"));

        for (Path c : candidates) {
            Path norm = c.toAbsolutePath().normalize();
            if (Files.isRegularFile(norm.resolve("kernel/Kernel.java"))
                    && Files.isDirectory(norm.resolve("launcher/template/helpers"))) {
                return norm;
            }
        }
        throw new IllegalStateException("MK8 platform root not found. Pass --mk8 <path>, set MK8_ROOT, or place MK8 next to mk8-plugins.");
    }

    static Path createStage(Path repoRoot, Path mk8Root, Set<String> pluginFilter) throws IOException {
        Path stage = mk8Root.resolve("projects/_mk8p-" + System.currentTimeMillis());
        Files.createDirectories(stage);
        try {
            // Standard MK8 app template files & folders (required by Workspace.PROJECT_ROOT / tool-filesystem)
            Path tplStart = mk8Root.resolve("launcher/template/Start.java");
            if (Files.isRegularFile(tplStart)) {
                Files.writeString(stage.resolve("Start.java"),
                        Files.readString(tplStart).replace("__APP__", stage.getFileName().toString()));
            }
            for (String d : List.of("workspace", "data", "logs")) Files.createDirectories(stage.resolve(d));

            // Helpers: platform guaranteed helpers + mk8-plugins/shared/
            Path helpers = stage.resolve("helpers");
            Files.createDirectories(helpers);
            copyDirContents(mk8Root.resolve("launcher/template/helpers"), helpers);
            copyDirContents(repoRoot.resolve("shared"), helpers);

            // Always stage plugin-installer and mk8-registry so StagedVerify/StagedPublish/tests resolve
            Set<String> mustInclude = new LinkedHashSet<>(pluginFilter);
            if (!mustInclude.isEmpty()) {
                mustInclude.add("plugin-installer");
                mustInclude.add("mk8-registry");
            }

            for (String b : BUCKETS) {
                Path srcBucket = repoRoot.resolve(b);
                Path dstBucket = stage.resolve(b);
                Files.createDirectories(dstBucket);
                if (!Files.isDirectory(srcBucket)) continue;
                try (var s = Files.list(srcBucket)) {
                    for (Path entry : s.toList()) {
                        String name = entry.getFileName().toString();
                        if (Files.isRegularFile(entry)) {
                            Files.copy(entry, dstBucket.resolve(name), StandardCopyOption.REPLACE_EXISTING);
                        } else if (Files.isDirectory(entry) && (mustInclude.isEmpty() || mustInclude.contains(name))) {
                            copyTree(entry, dstBucket.resolve(name));
                        }
                    }
                }
            }
            if (Files.isDirectory(repoRoot.resolve("tests"))) copyTree(repoRoot.resolve("tests"), stage.resolve("tests"));
            if (Files.isDirectory(repoRoot.resolve("scripts"))) copyTree(repoRoot.resolve("scripts"), stage.resolve("scripts"));
            if (Files.isDirectory(repoRoot.resolve("recipes"))) copyTree(repoRoot.resolve("recipes"), stage.resolve("recipes"));
            return stage;
        } catch (Exception e) {
            deleteTree(stage);
            throw e;
        }
    }

    static int runJbang(Path workDir, String... args) throws Exception {
        List<String> cmd = new ArrayList<>();
        cmd.add(WINDOWS ? "jbang.cmd" : "jbang");
        cmd.addAll(Arrays.asList(args));
        ProcessBuilder pb = new ProcessBuilder(cmd).directory(workDir.toFile()).inheritIO();
        return pb.start().waitFor();
    }

    static void copyDirContents(Path src, Path dst) throws IOException {
        if (!Files.isDirectory(src)) return;
        Files.createDirectories(dst);
        try (var s = Files.list(src)) {
            for (Path f : s.filter(Files::isRegularFile).toList()) {
                Files.copy(f, dst.resolve(f.getFileName()), StandardCopyOption.REPLACE_EXISTING);
            }
        }
    }

    static void copyTree(Path src, Path dst) throws IOException {
        try (var walk = Files.walk(src)) {
            for (Path p : walk.toList()) {
                Path rel = src.relativize(p);
                Path target = dst.resolve(rel);
                if (Files.isDirectory(p)) Files.createDirectories(target);
                else Files.copy(p, target, StandardCopyOption.REPLACE_EXISTING);
            }
        }
    }

    static void deleteTree(Path root) {
        if (root == null || !Files.exists(root)) return;
        for (int attempt = 0; attempt < 15 && Files.exists(root); attempt++) {
            try (var walk = Files.walk(root)) {
                walk.sorted(Comparator.reverseOrder()).forEach(p -> {
                    try { Files.deleteIfExists(p); } catch (IOException ignored) {}
                });
            } catch (IOException ignored) {}
            if (Files.exists(root)) {
                try { Thread.sleep(200); } catch (InterruptedException e) { break; }
            }
        }
    }

    static String flagValue(String[] args, String flag) {
        for (int i = 0; i < args.length; i++) {
            if (args[i].equals(flag) && i + 1 < args.length) return args[i + 1];
            if (args[i].startsWith(flag + "=")) return args[i].substring(flag.length() + 1);
        }
        return null;
    }

    static boolean hasFlag(String[] args, String flag) {
        return Arrays.asList(args).contains(flag);
    }

    static Set<String> csvFlag(String[] args, String flag) {
        Set<String> out = new LinkedHashSet<>();
        for (int i = 0; i < args.length; i++) {
            if (args[i].equals(flag)) {
                while (i + 1 < args.length && !args[i + 1].startsWith("--")) {
                    for (String p : args[++i].split("[,\\s]+")) if (!p.isBlank()) out.add(p.strip());
                }
            } else if (args[i].startsWith(flag + "=")) {
                String raw = args[i].substring(flag.length() + 1);
                for (String p : raw.split("[,\\s]+")) if (!p.isBlank()) out.add(p.strip());
            }
        }
        return out;
    }

    static void appendFlags(List<String> cmd, String flag, Collection<String> values) {
        for (String v : values) {
            cmd.add(flag);
            cmd.add(v);
        }
    }
}
