///usr/bin/env jbang "$0" "$@" ; exit $?
//JAVA 21+
//SOURCES Stage.java

import java.io.InputStream;
import java.nio.file.*;
import java.util.*;
import java.util.zip.ZipEntry;
import java.util.zip.ZipInputStream;

/**
 * Lab — puts plugins of this repository into an MK8 application to try them live, packed exactly as
 * they would be published (Publish --dry-run: shared helpers embedded, registry rules checked).
 * Each plugin's folder in the application is replaced; its data/ and secrets stay. Restart the
 * application (or the plugin) afterwards to load the new version.
 *
 * Usage:
 *   jbang scripts/Lab.java --app <name> --plugin a[,b] [--mk8 <path>]
 */
public class Lab {

    public static void main(String[] args) throws Exception {
        Path repo = Stage.resolveRepoRoot();
        Path mk8 = Stage.resolveMk8Root(repo, Stage.flagValue(args, "--mk8"));
        String app = Stage.flagValue(args, "--app");
        Set<String> plugins = Stage.csvFlag(args, "--plugin");
        if (app == null || app.isBlank() || plugins.isEmpty()) {
            System.err.println("Usage: jbang scripts/Lab.java --app <name> --plugin a[,b] [--mk8 <path>]");
            System.exit(2);
        }
        Path appRoot = mk8.resolve("projects").resolve(app);
        if (!Files.isRegularFile(appRoot.resolve("app.json"))) {
            System.err.println("No application '" + app + "' in " + mk8.resolve("projects") + " (create it with: jbang mk8 new <recipe> " + app + ")");
            System.exit(2);
        }

        List<String> pArgs = new ArrayList<>(List.of("scripts/Publish.java", "--dry-run", "--skip-test", "--mk8", mk8.toString()));
        Stage.appendFlags(pArgs, "--plugin", plugins);
        int code = Stage.runJbang(repo, pArgs.toArray(String[]::new));
        if (code != 0) System.exit(code);

        for (String id : plugins) {
            Path src = source(repo, id);
            String version = version(src.resolve("plugin.json"));
            Path zip = repo.resolve("dist").resolve(id + "-" + version + ".zip");
            if (!Files.isRegularFile(zip)) throw new IllegalStateException("not packed: " + zip);
            Path bucket = appRoot.resolve(src.getParent().getFileName().toString());
            Path target = bucket.resolve(id);
            Stage.deleteTree(target);
            unzip(zip, bucket);
            if (!Files.isRegularFile(target.resolve("plugin.json")))
                throw new IllegalStateException(zip.getFileName() + " did not unpack into " + target);
            System.out.println("  LAB     " + id + "@" + version + " -> " + mk8.relativize(target));
        }
        System.out.println("Restart '" + app + "' (or the plugins) to load them.");
    }

    /** The plugin's folder in this repository: whichever top-level folder holds <id>/plugin.json. */
    static Path source(Path repo, String id) throws Exception {
        try (var dirs = Files.list(repo)) {
            List<Path> found = dirs.filter(d -> Files.isRegularFile(d.resolve(id).resolve("plugin.json")))
                    .map(d -> d.resolve(id)).toList();
            if (found.size() != 1) throw new IllegalArgumentException("plugin '" + id + "': " + found.size() + " folders in " + repo);
            return found.get(0);
        }
    }

    /** The plugin's version: its plugin.json "version" (pure JDK, like Stage). */
    static String version(Path pluginJson) throws Exception {
        var m = java.util.regex.Pattern.compile("\"version\"\\s*:\\s*\"([^\"]+)\"").matcher(Files.readString(pluginJson));
        if (!m.find()) throw new IllegalStateException("no version in " + pluginJson);
        return m.group(1);
    }

    /** Unpacks inside dir only: an entry that would land outside it is refused. */
    static void unzip(Path zip, Path dir) throws Exception {
        Path root = dir.toAbsolutePath().normalize();
        try (InputStream in = Files.newInputStream(zip); ZipInputStream z = new ZipInputStream(in)) {
            for (ZipEntry e; (e = z.getNextEntry()) != null; ) {
                Path out = root.resolve(e.getName()).normalize();
                if (!out.startsWith(root)) throw new SecurityException("entry outside the folder: " + e.getName());
                if (e.isDirectory()) { Files.createDirectories(out); continue; }
                Files.createDirectories(out.getParent());
                Files.copy(z, out, StandardCopyOption.REPLACE_EXISTING);
            }
        }
    }
}
