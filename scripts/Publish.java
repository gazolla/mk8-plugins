///usr/bin/env jbang "$0" "$@" ; exit $?
//JAVA 26+
//SOURCES Stage.java

import java.io.BufferedReader;
import java.io.InputStreamReader;
import java.nio.file.*;
import java.util.*;

/**
 * Publish — verifies, packs into dist/, and publishes plugins or recipes to mk8.tools.
 *
 * Usage:
 *   jbang scripts/Publish.java --plugin tool-github[,tool-postgres] [--dry-run] [--token-file <path>]
 *   jbang scripts/Publish.java --changed [--base origin/main] [--dry-run]
 *   jbang scripts/Publish.java --recipe kiwi-base [--dry-run]
 */
public class Publish {

    public static void main(String[] args) throws Exception {
        Path repo = Stage.resolveRepoRoot();
        Path mk8 = Stage.resolveMk8Root(repo, Stage.flagValue(args, "--mk8"));
        boolean dryRun = Stage.hasFlag(args, "--dry-run");
        boolean skipTest = Stage.hasFlag(args, "--skip-test");

        Set<String> plugins = new LinkedHashSet<>(Stage.csvFlag(args, "--plugin"));
        Set<String> recipes = new LinkedHashSet<>(Stage.csvFlag(args, "--recipe"));
        if (Stage.hasFlag(args, "--changed")) {
            String base = Optional.ofNullable(Stage.flagValue(args, "--base")).orElse("origin/main");
            plugins.addAll(changedPlugins(repo, base));
        }
        if (plugins.isEmpty() && recipes.isEmpty()) {
            System.out.println("No plugins or recipes selected. Nothing to publish.");
            return;
        }

        if (!skipTest && !plugins.isEmpty()) {
            List<String> tArgs = new ArrayList<>();
            tArgs.add("scripts/Test.java");
            tArgs.add("--mk8");
            tArgs.add(mk8.toString());
            Stage.appendFlags(tArgs, "--plugin", plugins);
            if (Stage.hasFlag(args, "--offline")) tArgs.add("--offline");
            int tCode = Stage.runJbang(repo, tArgs.toArray(String[]::new));
            if (tCode != 0) System.exit(tCode);
        }

        int exitCode = 0;
        Path stage = Stage.createStage(repo, mk8, plugins);
        try {
            List<String> pArgs = new ArrayList<>();
            pArgs.add("scripts/StagedPublish.java");
            pArgs.add("--dist");
            pArgs.add(repo.resolve("dist").toString());
            Stage.appendFlags(pArgs, "--plugin", plugins);
            Stage.appendFlags(pArgs, "--recipe", recipes);
            if (dryRun) pArgs.add("--dry-run");
            for (String f : List.of("--token-file", "--changelog", "--repo-url", "--registry")) {
                String v = Stage.flagValue(args, f);
                if (v != null && !v.isBlank()) {
                    pArgs.add(f);
                    pArgs.add(v);
                }
            }
            exitCode = Stage.runJbang(stage, pArgs.toArray(String[]::new));
        } finally {
            Stage.deleteTree(stage);
        }
        if (exitCode != 0) System.exit(exitCode);
    }

    static Set<String> changedPlugins(Path repo, String base) throws Exception {
        Process p = new ProcessBuilder("git", "diff", "--name-only", base + "...HEAD")
                .directory(repo.toFile()).redirectErrorStream(true).start();
        Set<String> out = new LinkedHashSet<>();
        try (var r = new BufferedReader(new InputStreamReader(p.getInputStream()))) {
            for (String line; (line = r.readLine()) != null; ) {
                String[] parts = line.replace('\\', '/').split("/");
                if (parts.length >= 2 && Set.of("tools", "system", "agents").contains(parts[0])) {
                    if (Files.isDirectory(repo.resolve(parts[0]).resolve(parts[1]))) out.add(parts[1]);
                }
            }
        }
        p.waitFor();
        return out;
    }
}
