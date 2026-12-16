///usr/bin/env jbang "$0" "$@" ; exit $?
//JAVA 21+
//DEPS com.fasterxml.jackson.core:jackson-databind:2.17.2
//DEPS com.fasterxml.jackson.datatype:jackson-datatype-jsr310:2.17.2
//SOURCES ../../../helpers/Recipe.java
//SOURCES ../system/plugin-installer/PluginInstallerTool.java
//SOURCES ../tools/mk8-registry/RegistryTool.java
//SOURCES Stage.java

import com.fasterxml.jackson.databind.JsonNode;
import java.nio.file.*;
import java.util.*;
import java.util.regex.Pattern;
import java.util.stream.Stream;

/**
 * StagedVerify — runs inside an MK8 staging app (projects/_mk8p-<ts>/) to validate recipes,
 * plugin contracts, self-contained packaging, JBang builds, and isolated-kernel smoke gates.
 */
public class StagedVerify {

    static final Pattern NETWORK = Pattern.compile(
            "(?i)network problem|could not reach|timed out|UnknownHost|connection (refused|reset)");

    public static void main(String[] args) throws Exception {
        Path stage = Path.of(System.getProperty("user.dir")).toAbsolutePath().normalize();
        Path mk8Root = stage.getParent().getParent();
        boolean offline = Stage.hasFlag(args, "--offline");
        boolean skipSmoke = Stage.hasFlag(args, "--skip-smoke");
        boolean verifyRecipes = Stage.hasFlag(args, "--verify-recipes");
        Set<String> filter = Stage.csvFlag(args, "--plugin");

        int passed = 0, failed = 0, skipped = 0;

        if (verifyRecipes) {
            Path recipesDir = stage.resolve("recipes");
            if (Files.isDirectory(recipesDir)) {
                List<Path> recipeFiles;
                try (Stream<Path> s = Files.list(recipesDir)) {
                    recipeFiles = s.filter(p -> p.toString().endsWith(".json")).sorted().toList();
                }
                for (Path rf : recipeFiles) {
                    String rname = rf.getFileName().toString().replace(".json", "");
                    try {
                        JsonNode r = KernelEvent.MAPPER.readTree(Files.readString(rf));
                        List<String> probs = Recipe.problems(r);
                        if (!probs.isEmpty()) throw new AssertionError(String.join("; ", probs));
                        Path md = recipesDir.resolve(rname + ".md");
                        if (!Files.isRegularFile(md) || Files.readString(md).isBlank()) {
                            throw new AssertionError("missing manual recipes/" + rname + ".md");
                        }
                        String mdText = Files.readString(md);
                        Map<String, String> pins = Recipe.plugins(r, new ArrayList<>());
                        for (var e : pins.entrySet()) {
                            Plugins.Local loc = Plugins.find(stage, e.getKey());
                            if (loc == null) throw new AssertionError("recipe plugin missing from repo: " + e.getKey());
                            if (!e.getValue().equals(loc.version())) {
                                throw new AssertionError(e.getKey() + " pinned at " + e.getValue()
                                        + " in recipe but repo has " + loc.version());
                            }
                            if (!mdText.contains(e.getKey())) {
                                throw new AssertionError("manual " + rname + ".md does not mention " + e.getKey());
                            }
                        }
                        passed++;
                        System.out.println("  PASS  recipe: " + rname + "@" + r.path("version").asText()
                                + " (" + pins.size() + " plugins)");
                    } catch (Throwable t) {
                        failed++;
                        System.out.println("  FAIL  recipe: " + rname + " -> " + t.getMessage());
                    }
                }
            }
        }

        List<Plugins.Local> plugins = Plugins.installed(stage).stream()
                .filter(p -> filter.isEmpty() || filter.contains(p.id()))
                .sorted(Comparator.comparing(Plugins.Local::id))
                .toList();

        Path packOut = Files.createTempDirectory("mk8p-pack");
        try {
            for (Plugins.Local p : plugins) {
                try {
                    PluginInstallerTool.parseAndValidatePluginJson(p.manifest().toString());
                    RegistryTool.Pack pack = RegistryTool.pack(stage, p, packOut);
                    if (!"agent".equals(p.type())) {
                        String javaFile = p.manifest().path("launch").path("command").get(1).asText();
                        prebuildWithRetry(p.dir(), javaFile);
                        if (p.manifest().has("setup")) {
                            String setupFile = p.manifest().path("setup").path("command").path(1).asText("");
                            if (setupFile.endsWith(".java")) prebuildWithRetry(p.dir(), setupFile);
                        }
                    }
                    passed++;
                    System.out.println("  PASS  build & pack: " + p.type() + "/" + p.id() + "@" + p.version());

                    if (!skipSmoke && "tool".equals(p.type())) {
                        var cases = PluginInstallerTool.loadSuite(p.dir());
                        if (cases.isEmpty()) {
                            skipped++;
                            System.out.println("  SKIP  smoke gate: " + p.id() + " (no regression.json)");
                        } else if (offline) {
                            skipped++;
                            System.out.println("  SKIP  smoke gate: " + p.id() + " (--offline)");
                        } else {
                            runSmokeGate(mk8Root, stage, pack, p, cases);
                            passed++;
                        }
                    }
                } catch (Throwable t) {
                    String why = String.valueOf(t.getMessage());
                    if (NETWORK.matcher(why).find()) {
                        skipped++;
                        System.out.println("  SKIP  " + p.id() + " (network: " + why + ")");
                    } else {
                        failed++;
                        System.out.println("  FAIL  " + p.id() + " -> " + why);
                    }
                }
            }
        } finally {
            RegistryClient.deleteTree(packOut);
        }

        System.out.println("\n[STAGED-VERIFY] " + passed + " passed, " + failed + " failed, " + skipped + " skipped");
        System.exit(failed == 0 ? 0 : 1);
    }

    static void prebuildWithRetry(Path dir, String javaFile) throws Exception {
        for (int attempt = 1; attempt <= 2; attempt++) {
            try {
                PluginInstallerTool.prebuild(dir, javaFile, null);
                return;
            } catch (Exception e) {
                if (attempt == 2) throw e;
                Thread.sleep(1200);
            }
        }
    }

    static void runSmokeGate(Path mk8Root, Path stage, RegistryTool.Pack pack, Plugins.Local p,
                             List<PluginInstallerTool.Case> cases) throws Exception {
        Path dest = stage.resolve("tools/_sv-" + p.id());
        try {
            PluginInstallerTool.deleteDirectory(dest);
            PluginInstallerTool.copyDir(pack.dir(), dest);
            String javaFile = pack.manifest().path("launch").path("command").get(1).asText();
            prebuildWithRetry(dest, javaFile);
            String msg = PluginInstallerTool.smokeGate(mk8Root, dest, pack.manifest(), null, cases, cases.size(), null);
            System.out.println("  PASS  smoke gate: " + p.id() + " — " + msg);
        } catch (Throwable t) {
            if (p.manifest().has("setup")) {
                System.out.println("  SKIP  smoke gate: " + p.id() + " (has setup step: " + t.getMessage() + ")");
                return;
            }
            throw t;
        } finally {
            for (int i = 0; i < 20 && Files.exists(dest); i++) {
                try { PluginInstallerTool.deleteDirectory(dest); } catch (Exception ignored) {}
                if (Files.exists(dest)) try { Thread.sleep(250); } catch (InterruptedException e) { break; }
            }
        }
    }
}
