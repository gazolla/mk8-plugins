///usr/bin/env jbang "$0" "$@" ; exit $?
//JAVA 26+
//DEPS com.fasterxml.jackson.core:jackson-databind:2.17.2
//DEPS com.fasterxml.jackson.datatype:jackson-datatype-jsr310:2.17.2
//SOURCES ../../../helpers/Recipe.java
//SOURCES ../system/plugin-installer/PluginInstallerTool.java
//SOURCES ../tools/mk8-registry/RegistryTool.java
//SOURCES Stage.java

import com.fasterxml.jackson.databind.JsonNode;
import java.net.URI;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.time.Duration;
import java.util.*;

/**
 * StagedPublish — runs inside an MK8 staging app to validate, pack and publish plugins or recipes
 * to mk8.tools (never logging tokens).
 */
public class StagedPublish {

    public static void main(String[] args) throws Exception {
        Path stage = Path.of(System.getProperty("user.dir")).toAbsolutePath().normalize();
        String registryUrl = Stage.flagValue(args, "--registry");
        if (registryUrl == null || registryUrl.isBlank()) registryUrl = System.getenv("MK8_REGISTRY_URL");
        if (registryUrl != null && !registryUrl.isBlank()) RegistryClient.base = registryUrl.replaceAll("/+$", "");

        boolean dryRun = Stage.hasFlag(args, "--dry-run");
        String changelog = Optional.ofNullable(Stage.flagValue(args, "--changelog")).orElse("");
        String repoUrl = Optional.ofNullable(Stage.flagValue(args, "--repo-url")).orElse("https://github.com/gazolla/mk8-plugins");
        String distPath = Optional.ofNullable(Stage.flagValue(args, "--dist")).orElse(stage.resolve("dist").toString());
        Path dist = Path.of(distPath);
        Files.createDirectories(dist);

        Set<String> pluginIds = Stage.csvFlag(args, "--plugin");
        Set<String> recipeNames = Stage.csvFlag(args, "--recipe");
        if (pluginIds.isEmpty() && recipeNames.isEmpty()) {
            throw new IllegalArgumentException("Specify --plugin <id[,id2]> or --recipe <name[,name2]>");
        }

        String token = dryRun ? null : readToken(Stage.flagValue(args, "--token-file"));
        if (!dryRun) {
            String user = RegistryClient.whoami(token);
            System.out.println("[PUBLISH] Authenticated on " + RegistryClient.base + " as @" + (user != null ? user : "(unknown)"));
        }

        for (String id : pluginIds) {
            Plugins.Local p = Plugins.find(stage, id);
            if (p == null) throw new IllegalStateException("Plugin not found: " + id);
            JsonNode remote = null;
            try {
                remote = RegistryClient.detailOrNull(id);
            } catch (Exception e) {
                if (!dryRun) throw e;
            }
            String remoteVer = remote != null ? remote.path("latestVersion").asText("") : "";
            if (!remoteVer.isEmpty() && Plugins.compareVersions(p.version(), remoteVer) <= 0) {
                if (dryRun) {
                    System.out.println("  NOTE    " + id + "@" + p.version()
                            + " matches or is older than published " + remoteVer + " (bump version before live publish)");
                } else {
                    throw new IllegalStateException(id + "@" + p.version() + " is not newer than published " + remoteVer
                            + " — bump version in plugin.json first.");
                }
            }
            RegistryTool.Pack pack = RegistryTool.pack(stage, p, dist);
            RegistryClient.deleteTree(pack.dir());
            System.out.println("  PACK    " + id + "@" + p.version() + " -> " + pack.zip().getFileName()
                    + " (" + pack.size() + " bytes, sha256=" + pack.sha256() + ")");
            if (dryRun) continue;

            String note = changelog.isBlank() ? "Release " + id + " " + p.version() : changelog;
            RegistryTool.upload(pack.zip(), token, note, repoUrl);
            JsonNode detail = RegistryClient.detail(id);
            String latest = detail.path("latestVersion").asText("");
            String catSha = RegistryClient.versionEntry(detail, latest).path("sha256").asText("");
            byte[] downloaded = RegistryClient.bundle(id, latest, catSha);
            String dlSha = RegistryClient.sha256(downloaded);
            if (!dlSha.equals(pack.sha256())) {
                throw new IllegalStateException("SHA mismatch after upload for " + id);
            }
            System.out.println("  LIVE    " + id + "@" + latest + " verified at " + RegistryClient.base + "/plugins/" + id);
        }

        for (String name : recipeNames) {
            Path rf = stage.resolve("recipes").resolve(name + ".json");
            Path mf = stage.resolve("recipes").resolve(name + ".md");
            if (!Files.isRegularFile(rf)) throw new IllegalStateException("Recipe file missing: " + rf);
            JsonNode recipe = KernelEvent.MAPPER.readTree(Files.readString(rf));
            List<String> probs = Recipe.problems(recipe);
            if (!probs.isEmpty()) throw new IllegalStateException("Invalid recipe " + name + ": " + String.join("; ", probs));
            if (!Files.isRegularFile(mf) || Files.readString(mf).isBlank()) {
                throw new IllegalStateException("Recipe manual missing: " + mf);
            }
            String ver = recipe.path("version").asText("");
            System.out.println("  RECIPE  " + name + "@" + ver + " validated (" + recipe.path("plugins").size() + " plugins)");
            if (dryRun) continue;

            // multipart/form-data, as the registry expects: the recipe file and its manual, as they are.
            String boundary = "----mk8p" + java.util.UUID.randomUUID().toString().replace("-", "");
            var body = new java.io.ByteArrayOutputStream();
            for (Path part : List.of(rf, mf)) {
                String field = part == rf ? "recipe" : "readme";
                body.writeBytes(("--" + boundary + "\r\nContent-Disposition: form-data; name=\"" + field + "\"; filename=\""
                        + part.getFileName() + "\"\r\nContent-Type: application/octet-stream\r\n\r\n").getBytes(java.nio.charset.StandardCharsets.UTF_8));
                body.writeBytes(Files.readAllBytes(part));
                body.writeBytes("\r\n".getBytes(java.nio.charset.StandardCharsets.UTF_8));
            }
            body.writeBytes(("--" + boundary + "--\r\n").getBytes(java.nio.charset.StandardCharsets.UTF_8));
            HttpRequest req = HttpRequest.newBuilder(URI.create(RegistryClient.base + "/api/recipes"))
                    .timeout(Duration.ofSeconds(30))
                    .header("Authorization", "Bearer " + token)
                    .header("Content-Type", "multipart/form-data; boundary=" + boundary)
                    .header("User-Agent", "mk8-plugins/Publish")
                    .POST(HttpRequest.BodyPublishers.ofByteArray(body.toByteArray()))
                    .build();
            HttpResponse<String> resp = Net.CLIENT.send(req, HttpResponse.BodyHandlers.ofString());
            if (resp.statusCode() != 200 && resp.statusCode() != 201) {
                throw new IllegalStateException("POST /api/recipes failed HTTP " + resp.statusCode() + ": " + resp.body());
            }
            System.out.println("  LIVE    recipe " + name + "@" + ver + " published on " + RegistryClient.base);
        }
    }

    static String readToken(String explicitFile) throws Exception {
        if (explicitFile != null && !explicitFile.isBlank()) {
            String t = Files.readString(Path.of(explicitFile)).strip();
            if (!t.isEmpty()) return t;
        }
        String env = System.getenv("MK8_TOOLS_TOKEN");
        if (env != null && !env.isBlank()) return env.strip();
        String envFile = System.getenv("MK8_TOOLS_TOKEN_FILE");
        if (envFile != null && !envFile.isBlank()) {
            String t = Files.readString(Path.of(envFile)).strip();
            if (!t.isEmpty()) return t;
        }
        Path homeTok = Path.of(System.getProperty("user.home"), ".mk8", "token");
        if (Files.isRegularFile(homeTok)) {
            String t = Files.readString(homeTok).strip();
            if (!t.isEmpty()) return t;
        }
        throw new IllegalStateException("No publishing token found. Set MK8_TOOLS_TOKEN, --token-file <path>, or ~/.mk8/token");
    }
}
