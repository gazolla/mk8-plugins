///usr/bin/env jbang "$0" "$@" ; exit $?
//JAVA 26+
//SOURCES Stage.java

import java.nio.file.*;
import java.util.*;

/**
 * Test — portable test runner for mk8-plugins.
 *
 * Stages plugins + shared helpers into a temporary app folder inside an MK8 platform checkout,
 * checks that every plugin declares the MK8_* variables it reads, validates recipes, builds every plugin, runs NativeToolsTests and isolated-kernel smoke gates.
 *
 * Usage:
 *   jbang scripts/Test.java [--mk8 <path>] [--plugin a,b] [--offline] [--skip-smoke]
 */
public class Test {

    public static void main(String[] args) throws Exception {
        Path repo = Stage.resolveRepoRoot();
        Path mk8 = Stage.resolveMk8Root(repo, Stage.flagValue(args, "--mk8"));
        Set<String> filter = Stage.csvFlag(args, "--plugin");
        boolean offline = Stage.hasFlag(args, "--offline");
        boolean skipSmoke = Stage.hasFlag(args, "--skip-smoke");

        System.out.println("[TEST] mk8-plugins=" + repo);
        System.out.println("[TEST] MK8=" + mk8 + (filter.isEmpty() ? "" : " filter=" + filter));

        Set<String> nativeTools = Set.of(
                "tool-github", "tool-firecrawl", "tool-postgres",
                "tool-obsidian", "tool-cloudflare", "tool-railway",
                "tool-context7", "tool-sqlite", "tool-linear",
                "tool-todoist", "tool-sentry", "tool-notion",
                "tool-pdf", "tool-vision", "tool-render");
        boolean runNative = filter.isEmpty() || filter.stream().anyMatch(nativeTools::contains);
        Set<String> stageFilter = new LinkedHashSet<>(filter);
        if (!stageFilter.isEmpty() && runNative) stageFilter.addAll(nativeTools);
        Set<String> mcpAndTriage = Set.of("mcp", "triage");                  // McpEnvTests checks the two together
        boolean runMcp = filter.isEmpty() || filter.stream().anyMatch(mcpAndTriage::contains);
        if (!stageFilter.isEmpty() && runMcp) stageFilter.addAll(mcpAndTriage);

        int exitCode = Stage.runJbang(repo, "tests/EnvDeclarationTests.java", "--mk8", mk8.toString());
        if (exitCode != 0) System.exit(exitCode);
        Path stage = Stage.createStage(repo, mk8, stageFilter);
        try {
            List<String> verifyArgs = new ArrayList<>();
            verifyArgs.add("scripts/StagedVerify.java");
            if (filter.isEmpty()) verifyArgs.add("--verify-recipes");
            else Stage.appendFlags(verifyArgs, "--plugin", filter);
            if (offline) verifyArgs.add("--offline");
            if (skipSmoke) verifyArgs.add("--skip-smoke");

            exitCode = Stage.runJbang(stage, verifyArgs.toArray(String[]::new));
            if (exitCode == 0 && runNative) {
                System.out.println("\n[TEST] Running tests/NativeToolsTests.java...");
                exitCode = Stage.runJbang(stage, "tests/NativeToolsTests.java", "--offline");
            }
            if (exitCode == 0 && (filter.isEmpty() || filter.contains("triage")))
                exitCode = Stage.runJbang(stage, "tests/TriageMaskTests.java");
            if (exitCode == 0 && (filter.isEmpty() || filter.contains("google-calendar")))
                exitCode = Stage.runJbang(stage, "tests/GoogleCalendarTests.java");
            if (exitCode == 0 && (filter.isEmpty() || filter.contains("discord")))
                exitCode = Stage.runJbang(stage, "tests/DiscordTests.java");
            if (exitCode == 0 && (filter.isEmpty() || filter.contains("telegram")))
                exitCode = Stage.runJbang(stage, "tests/TelegramUploadTests.java");
            if (exitCode == 0 && (filter.isEmpty() || filter.containsAll(List.of("tool-calendar", "tool-pdf"))))
                exitCode = Stage.runJbang(stage, "tests/CalendarToolTests.java");
            if (exitCode == 0 && (filter.isEmpty() || filter.containsAll(List.of("console", "telegram", "discord"))))
                exitCode = Stage.runJbang(stage, "tests/ChannelLanguageTests.java");
            if (exitCode == 0 && (filter.isEmpty() || filter.containsAll(List.of("console", "telegram", "discord"))))
                exitCode = Stage.runJbang(stage, "tests/ChannelNotesTests.java");
            if (exitCode == 0 && (filter.isEmpty() || filter.containsAll(List.of("platform", "console", "telegram", "discord"))))
                exitCode = Stage.runJbang(stage, "tests/PlatformCommandsTests.java");
            if (exitCode == 0 && (filter.isEmpty() || filter.containsAll(List.of("telegram", "discord", "family", "budget"))))
                exitCode = Stage.runJbang(stage, "tests/PairingTests.java");
            if (exitCode == 0 && (filter.isEmpty() || filter.containsAll(List.of("telegram", "discord", "family"))))
                exitCode = Stage.runJbang(stage, "tests/InviteTests.java");
            if (exitCode == 0 && (filter.isEmpty() || filter.containsAll(List.of("tool-lists", "family", "gmail-watch"))))
                exitCode = Stage.runJbang(stage, "tests/FamilyExpansionPhaseBTests.java");
            if (exitCode == 0 && (filter.isEmpty() || filter.contains("family-home")))
                exitCode = Stage.runJbang(stage, "tests/FamilyHomeTests.java");
            if (exitCode == 0 && (filter.isEmpty() || filter.contains("family-finance")))
                exitCode = Stage.runJbang(stage, "tests/FamilyFinanceTests.java");
            if (exitCode == 0 && (filter.isEmpty() || filter.contains("tool-home-assistant")))
                exitCode = Stage.runJbang(stage, "tests/HomeAssistantToolTests.java");
            if (exitCode == 0 && (filter.isEmpty() || filter.contains("workflow")))
                exitCode = Stage.runJbang(stage, "tests/PlanReaderTests.java");
            if (exitCode == 0 && (filter.isEmpty() || filter.containsAll(List.of("tool-compute", "tool-filesystem", "tool-render"))))
                exitCode = Stage.runJbang(stage, "tests/JsonFileTests.java");
            if (exitCode == 0 && runMcp)
                exitCode = Stage.runJbang(stage, "tests/McpEnvTests.java");
            if (exitCode == 0) System.out.println("\n[TEST] ALL CHECKS PASSED");
        } finally {
            Stage.deleteTree(stage);
        }
        if (exitCode != 0) System.exit(exitCode);
    }
}
