///usr/bin/env jbang "$0" "$@" ; exit $?
//JAVA 26+
//DEPS com.fasterxml.jackson.core:jackson-databind:2.17.2
//DEPS com.fasterxml.jackson.datatype:jackson-datatype-jsr310:2.17.2
//SOURCES ../system/plugin-installer/PluginInstallerTool.java
//SOURCES ../tools/mk8-registry/RegistryTool.java
//SOURCES ../tools/tool-github/GitHubTool.java
//SOURCES ../tools/tool-firecrawl/FirecrawlTool.java
//SOURCES ../tools/tool-postgres/PostgresTool.java
//SOURCES ../tools/tool-obsidian/ObsidianTool.java
//SOURCES ../tools/tool-cloudflare/CloudflareTool.java
//SOURCES ../tools/tool-railway/RailwayTool.java
//SOURCES ../tools/tool-context7/Context7Tool.java
//SOURCES ../tools/tool-sqlite/SqliteTool.java
//SOURCES ../tools/tool-linear/LinearTool.java
//SOURCES ../tools/tool-todoist/TodoistTool.java
//SOURCES ../tools/tool-sentry/SentryTool.java
//SOURCES ../tools/tool-notion/NotionTool.java
//SOURCES ../tools/tool-pdf/PdfTool.java
//SOURCES ../tools/tool-vision/VisionTool.java
//SOURCES ../tools/tool-render/RenderTool.java

import com.fasterxml.jackson.databind.JsonNode;
import java.io.ByteArrayOutputStream;
import java.lang.reflect.Proxy;
import java.math.BigInteger;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.security.KeyPair;
import java.security.KeyPairGenerator;
import java.security.KeyStore;
import java.security.cert.Certificate;
import java.security.cert.X509Certificate;
import java.sql.*;
import java.util.*;
import java.util.regex.Pattern;
import org.apache.pdfbox.pdmodel.PDDocument;
import org.apache.pdfbox.pdmodel.PDPage;
import org.apache.pdfbox.pdmodel.PDPageContentStream;
import org.apache.pdfbox.pdmodel.font.PDType1Font;
import org.apache.pdfbox.pdmodel.font.Standard14Fonts;
import org.bouncycastle.asn1.x500.X500Name;
import org.bouncycastle.cert.jcajce.JcaX509CertificateConverter;
import org.bouncycastle.cert.jcajce.JcaX509v3CertificateBuilder;
import org.bouncycastle.operator.jcajce.JcaContentSignerBuilder;

/**
 * NativeToolsTests — contract, unit, packaging and isolated-kernel smoke-gate tests for 15
 * native tools (executed inside an MK8 staging app directory).
 */
public class NativeToolsTests {

    static final Path APP = Path.of(System.getProperty("user.dir")).toAbsolutePath().normalize();
    static final Path ROOT = APP.getParent().getParent();
    static final Path TOOLS = APP.resolve("tools");
    static final List<String> TARGET_TOOLS = List.of(
            "tool-github", "tool-firecrawl", "tool-postgres",
            "tool-obsidian", "tool-cloudflare", "tool-railway",
            "tool-context7", "tool-sqlite", "tool-linear",
            "tool-todoist", "tool-sentry", "tool-notion",
            "tool-pdf", "tool-vision", "tool-render");
    static final Pattern SOURCES = Pattern.compile("(?m)^//SOURCES\\s+(\\S+)");
    static final Pattern NETWORK = Pattern.compile(
            "(?i)network problem|could not reach|timed out|UnknownHost|connection (refused|reset)");

    static int passed = 0, failed = 0, skipped = 0;

    public static void main(String[] args) throws Exception {
        boolean offline = List.of(args).contains("--offline");
        if (offline) namesWithoutDns();

        for (String name : TARGET_TOOLS) {
            Path dir = TOOLS.resolve(name);
            test("contract & package rules: " + name, () -> contractAndPackage(dir));
        }

        test("secrets: every plugin reads the keys it declares with SecretClient.resolve (vault, then .env)", NativeToolsTests::secretsOneWay);
        test("ApiClient: vault/env precedence, SSRF guard, HTTP error handling", NativeToolsTests::apiClientTests);
        test("tool-github: search, repo/tree/file/releases, issues, pulls, actions, write guards", NativeToolsTests::githubTests);
        test("tool-firecrawl: scrape, map, crawl (+workspace save), extract, SSRF guard", NativeToolsTests::firecrawlTests);
        test("tool-postgres: DSN parser, SQL read-only guard, schema, query, execute", NativeToolsTests::postgresTests);
        test("tool-obsidian: list, search, read (frontmatter/wikilinks/backlinks), write, path guards", NativeToolsTests::obsidianTests);
        test("tool-cloudflare: zones, dns, workers/kv, dns_write, cache_purge, API error handling", NativeToolsTests::cloudflareTests);
        test("tool-railway: projects, deployments/logs, masked variables, deploy_control", NativeToolsTests::railwayTests);
        test("tool-context7: resolve, v3 search, v2 context, fetch + SSRF guard, 404", NativeToolsTests::context7Tests);
        test("tool-sqlite: workspace confinement, execute, schema, read-only query, CSV import/export, SQL guards", NativeToolsTests::sqliteTests);
        test("tool-linear: teams/states/cycles, list/search/get issues, issue_write + auth", NativeToolsTests::linearTests);
        test("tool-todoist: API v1 pagination, projects/sections/labels, tasks & task_write", NativeToolsTests::todoistTests);
        test("tool-sentry: orgs/projects, issues/latest_event stacktrace, issue_write", NativeToolsTests::sentryTests);
        test("tool-notion: search, read markdown, query data_source/legacy DB, create & append", NativeToolsTests::notionTests);
        test("tool-pdf: inspect, extract/scanned hint, render_pages PNG, merge/split/stamp, PAdES sign/verify + tamper detection", NativeToolsTests::pdfTests);
        test("tool-vision: describe compatibility, multi-image extract, JSON schema parse, Vault lookup", NativeToolsTests::visionTests);
        test("tool-render: PDF pageFormat/margins/headerFooter config, print CSS, workspace path guard", NativeToolsTests::renderTests);

        if (offline) {
            skipped++;
            System.out.println("  SKIP  packed smoke gates (--offline)");
        } else {
            for (String name : TARGET_TOOLS) packedSmokeGate(name);
        }

        System.out.println("\n" + passed + " passed, " + failed + " failed, " + skipped + " skipped");
        System.exit(failed == 0 ? 0 : 1);
    }

    /**
     * One way to read a key: SecretClient.resolve / pick, platform 1.0.4 (the vault, then the environment, which the
     * kernel fills with a declared house key only). A plugin that reads a key it declares in "secrets"
     * with System.getenv, or the vault with SecretClient.get, skips one of the two — so the setup
     * says ready and the tool fails, or a person's own key comes from the owner's .env. Setup steps
     * (run before the kernel, from .env) and the vault itself are not plugins reading a key.
     */
    static void secretsOneWay() throws Exception {
        List<String> problems = new ArrayList<>();
        for (String kind : List.of("tools", "system")) {
            if (!Files.isDirectory(APP.resolve(kind))) continue;
            try (var dirs = Files.list(APP.resolve(kind))) {
                for (Path dir : dirs.filter(d -> Files.isRegularFile(d.resolve("plugin.json"))).sorted().toList()) {
                    JsonNode pj = KernelEvent.MAPPER.readTree(Files.readString(dir.resolve("plugin.json")));
                    if ("vault".equals(pj.path("id").asText())) continue;
                    Set<String> keys = new TreeSet<>();
                    pj.path("secrets").forEach(x -> keys.add(x.path("key").asText()));
                    if (keys.isEmpty()) continue;
                    try (var files = Files.list(dir)) {
                        for (Path f : files.filter(x -> x.toString().endsWith(".java") && !x.getFileName().toString().endsWith("Setup.java")).toList()) {
                            String src = Files.readString(f);
                            if (src.contains("SecretClient.get(") && !f.getFileName().toString().equals("SecretClient.java"))
                                problems.add(dir.getFileName() + "/" + f.getFileName() + ": SecretClient.get — use SecretClient.resolve");
                            for (String k : keys)
                                if (src.contains("getenv(\"" + k + "\")"))
                                    problems.add(dir.getFileName() + "/" + f.getFileName() + ": System.getenv(\"" + k + "\") — use SecretClient.resolve");
                        }
                    }
                }
            }
        }
        if (!problems.isEmpty()) throw new AssertionError(String.join("; ", problems));
    }

    static void contractAndPackage(Path dir) throws Exception {
        JsonNode pj = KernelEvent.MAPPER.readTree(Files.readString(dir.resolve("plugin.json")));
        PluginInstallerTool.parseAndValidatePluginJson(pj.toString());
        List<String> problems = new ArrayList<>();
        String java = null;
        for (JsonNode c : pj.path("launch").path("command")) if (c.asText().endsWith(".java")) java = c.asText();
        if (java == null || !Files.isRegularFile(dir.resolve(java))) {
            throw new AssertionError("launch.command names no .java file in " + dir);
        }
        String src = Files.readString(dir.resolve(java));
        if (!src.startsWith("///usr/bin/env jbang")) problems.add(java + " lacks the JBang header");
        var m = SOURCES.matcher(src);
        while (m.find()) {
            if (!Files.isRegularFile(dir.resolve(m.group(1)).normalize())) problems.add("//SOURCES not found: " + m.group(1));
        }
        if (pj.path("description").asText("").isBlank()) problems.add("no description");
        Set<String> subs = texts(pj.path("subscribes")), pubs = texts(pj.path("publishes"));
        if (!subs.contains("capability.bid.request")) problems.add("does not subscribe capability.bid.request");
        for (String e : List.of("capability.register", "capability.result", "capability.error", "capability.bid.response")) {
            if (!pubs.contains(e)) problems.add("does not publish " + e);
        }
        for (JsonNode cap : pj.path("capabilities")) {
            String name = cap.path("name").asText(), trigger = cap.path("triggerEvent").asText();
            if (!names(src, trigger)) problems.add(name + ": code never handles " + trigger);
            if (!subs.contains(trigger)) problems.add(name + ": " + trigger + " is not subscribed");
            if (cap.path("description").asText("").isBlank()) problems.add(name + ": no description");
            cap.path("inputSchema").path("properties").fieldNames().forEachRemaining(f -> {
                if (!src.contains("\"" + f + "\"")) problems.add(name + ": input field " + f + " is never read");
            });
        }
        if (!Files.isRegularFile(dir.resolve("README.md"))) problems.add("README.md missing");
        if (!Files.isRegularFile(dir.resolve("regression.json"))) problems.add("regression.json missing");
        if (!problems.isEmpty()) throw new AssertionError(String.join("; ", problems));

        Path tmpOut = Files.createTempDirectory("mk8-pack-test");
        try {
            Plugins.Local local = Plugins.find(APP, pj.path("id").asText());
            check(local != null, "Plugins.find returned null for " + pj.path("id").asText());
            RegistryTool.Pack pack = RegistryTool.pack(APP, local, tmpOut);
            check(Files.isRegularFile(pack.zip()), "zip not created");
            check(pack.files().contains("plugin.json") && pack.files().contains("README.md")
                    && pack.files().contains("regression.json"), "required files missing in pack: " + pack.files());
        } finally {
            RegistryClient.deleteTree(tmpOut);
        }
    }

    /** The answers of the services are scripted, but each tool still resolves its host: here, never by the machine's DNS. */
    static void namesWithoutDns() throws Exception {
        StringBuilder hosts = new StringBuilder("127.0.0.1 localhost\n::1 localhost\n");
        for (String h : List.of("example.com", "www.example.com", "api.example.com", "api.github.com", "github.com", "api.firecrawl.dev",
                "api.cloudflare.com", "backboard.railway.app", "context7.com", "api.linear.app", "api.todoist.com", "sentry.io",
                "api.notion.com", "openrouter.ai", "nextjs.org")) hosts.append("93.184.215.14 ").append(h).append('\n');
        Path f = Path.of(System.getProperty("java.io.tmpdir"), "mk8-hosts-" + ProcessHandle.current().pid() + ".txt");   // createTempFile resolves a name
        f.toFile().deleteOnExit();
        Files.writeString(f, hosts);
        System.setProperty("jdk.net.hosts.file", f.toString());    // read once, when the first name is resolved
        check(java.net.InetAddress.getByName("api.github.com").getHostAddress().equals("93.184.215.14"), "a name was resolved before this");
    }

    static boolean names(String src, String event) {
        if (src.contains("\"" + event + "\"")) return true;
        for (int i = 1; i < event.length(); i++) {
            if (src.contains("\"" + event.substring(0, i) + "\"") && src.contains("\"" + event.substring(i) + "\"")) return true;
        }
        return false;
    }

    static Set<String> texts(JsonNode a) { Set<String> s = new HashSet<>(); a.forEach(n -> s.add(n.asText())); return s; }

    static void apiClientTests() throws Exception {
        expect(SecurityException.class,
                () -> Net.requirePublic(URI.create("http://127.0.0.1:8080/api")), "loopback blocked");
        expect(SecurityException.class,
                () -> Net.requirePublic(URI.create("http://169.254.169.254/latest/meta-data/")), "metadata blocked");
        expect(IllegalArgumentException.class,
                () -> Net.requirePublic(URI.create("file:///etc/passwd")), "file scheme blocked");

        var oldLookup = ApiClient.secretLookup;
        var oldTransport = ApiClient.transport;
        try {
            ApiClient.secretLookup = (k, s) -> "TEST_KEY".equals(k) ? "secret-from-vault" : null;
            check("secret-from-vault".equals(ApiClient.resolveSecret("TEST_KEY", "s-1")), "vault lookup");
            expect(IllegalStateException.class, () -> ApiClient.requireSecret("MISSING_KEY", null, "add it"), "missing secret");

            ApiClient.HttpResult unauth = new ApiClient.HttpResult(401, Map.of(), "{\"message\":\"Bad credentials\"}".getBytes(StandardCharsets.UTF_8));
            IllegalStateException e401 = ApiClient.httpFailure(unauth, "GitHub", "GITHUB_TOKEN", 200);
            check(e401.getMessage().contains("GITHUB_TOKEN") && e401.getMessage().contains("401"), "401 message: " + e401.getMessage());

            ApiClient.HttpResult rl = new ApiClient.HttpResult(429, Map.of("Retry-After", List.of("30")), "slow down".getBytes(StandardCharsets.UTF_8));
            IllegalStateException e429 = ApiClient.httpFailure(rl, "Firecrawl", "FIRECRAWL_API_KEY", 200);
            check(e429.getMessage().contains("429") && e429.getMessage().contains("30s"), "429 message: " + e429.getMessage());

            ApiClient.transport = (m, u, h, b, t, mb) -> okJson("{\"errors\":[{\"message\":\"Invalid teamId\"}]}");
            expect(IllegalStateException.class,
                    () -> ApiClient.postGraphql(URI.create("https://api.example.com/graphql"), Map.of(), "{ me { id } }", Map.of(), "TestGQL", "KEY", 5, 65536, 200),
                    "GraphQL error unwrapped");
        } finally {
            ApiClient.secretLookup = oldLookup;
            ApiClient.transport = oldTransport;
        }
    }

    static void githubTests() throws Exception {
        var oldLookup = ApiClient.secretLookup;
        var oldTransport = ApiClient.transport;
        var oldConfig = GitHubTool.config;
        try {
            GitHubTool.config = PluginConfig.load(TOOLS.resolve("tool-github/plugin.json").toString());
            Map<String, String> seenAuth = new HashMap<>();

            ApiClient.secretLookup = (k, s) -> null;
            JsonNode errNoTok = invoke(GitHubTool::handle, "tool.github.issue_write",
                    "{\"op\":\"create\",\"repo\":\"gazolla/MK8\",\"title\":\"x\"}");
            check("capability.error".equals(errNoTok.path("type").asText()), "expected error without token");
            check(errNoTok.path("reason").asText().contains("GITHUB_TOKEN"), "mentions token: " + errNoTok);

            JsonNode badRepo = invoke(GitHubTool::handle, "tool.github.repo",
                    "{\"op\":\"get\",\"repo\":\"../bad\"}");
            check("capability.error".equals(badRepo.path("type").asText()), "bad repo rejected");

            ApiClient.secretLookup = (k, s) -> "GITHUB_TOKEN".equals(k) ? "tok-gh-123" : null;
            ApiClient.transport = (method, uri, headers, body, timeout, maxBytes) -> {
                seenAuth.put(uri.getPath(), headers.getOrDefault("Authorization", ""));
                String path = uri.getPath();
                if ("GET".equals(method) && path.equals("/repos/gazolla/MK8")) {
                    return okJson("{\"full_name\":\"gazolla/MK8\",\"description\":\"Microkernel\",\"private\":false,\"default_branch\":\"main\",\"language\":\"Java\",\"stargazers_count\":42,\"forks_count\":5,\"open_issues_count\":1,\"pushed_at\":\"2026-12-01T00:00:00Z\",\"html_url\":\"https://github.com/gazolla/MK8\"}");
                }
                if ("GET".equals(method) && path.equals("/repos/gazolla/MK8/contents/README.md")) {
                    String b64 = Base64.getEncoder().encodeToString("# MK8 Hello".getBytes(StandardCharsets.UTF_8));
                    return okJson("{\"name\":\"README.md\",\"sha\":\"abc\",\"size\":11,\"html_url\":\"https://github.com/gazolla/MK8/blob/main/README.md\",\"content\":\"" + b64 + "\"}");
                }
                if ("GET".equals(method) && path.equals("/search/repositories")) {
                    return okJson("{\"total_count\":1,\"items\":[{\"full_name\":\"gazolla/MK8\",\"description\":\"Kernel\",\"language\":\"Java\",\"stargazers_count\":42,\"updated_at\":\"2026-12-01\",\"html_url\":\"https://github.com/gazolla/MK8\"}]}");
                }
                if ("GET".equals(method) && path.equals("/repos/gazolla/MK8/pulls/7")
                        && headers.getOrDefault("Accept", "").contains("diff")) {
                    return new ApiClient.HttpResult(200, Map.of(), "diff --git a/A.java b/A.java\n+ok\n".getBytes(StandardCharsets.UTF_8));
                }
                if ("GET".equals(method) && path.equals("/repos/gazolla/MK8/actions/runs")) {
                    return okJson("{\"workflow_runs\":[{\"id\":99,\"name\":\"CI\",\"status\":\"completed\",\"conclusion\":\"success\",\"head_branch\":\"main\",\"event\":\"push\",\"created_at\":\"2026-12-01\",\"html_url\":\"https://github.com/gazolla/MK8/actions/runs/99\"}]}");
                }
                if ("POST".equals(method) && path.equals("/repos/gazolla/MK8/issues")) {
                    return okJson("{\"number\":12,\"html_url\":\"https://github.com/gazolla/MK8/issues/12\"}");
                }
                throw new AssertionError("unexpected GitHub call: " + method + " " + uri);
            };

            JsonNode repoRes = invoke(GitHubTool::handle, "tool.github.repo", "{\"op\":\"get\",\"repo\":\"gazolla/MK8\"}");
            check("gazolla/MK8".equals(repoRes.path("result").path("fullName").asText()), "repo get: " + repoRes);
            check("Bearer tok-gh-123".equals(seenAuth.get("/repos/gazolla/MK8")), "auth header sent");

            JsonNode fileRes = invoke(GitHubTool::handle, "tool.github.repo", "{\"op\":\"file\",\"repo\":\"gazolla/MK8\",\"path\":\"/README.md\"}");
            check("# MK8 Hello".equals(fileRes.path("result").path("content").asText()), "base64 decoded: " + fileRes);

            JsonNode searchRes = invoke(GitHubTool::handle, "tool.github.search", "{\"kind\":\"repositories\",\"query\":\"mk8\"}");
            check(searchRes.path("result").path("totalCount").asInt() == 1, "search count");

            JsonNode diffRes = invoke(GitHubTool::handle, "tool.github.pulls", "{\"op\":\"diff\",\"repo\":\"gazolla/MK8\",\"number\":7}");
            check(diffRes.path("result").path("diff").asText().contains("+ok"), "diff content");

            JsonNode actRes = invoke(GitHubTool::handle, "tool.github.actions", "{\"op\":\"runs\",\"repo\":\"gazolla/MK8\"}");
            check("success".equals(actRes.path("result").path("runs").get(0).path("conclusion").asText()), "actions runs");

            JsonNode issueRes = invoke(GitHubTool::handle, "tool.github.issue_write",
                    "{\"op\":\"create\",\"repo\":\"gazolla/MK8\",\"title\":\"Bug\",\"labels\":[\"bug\"]}");
            check(issueRes.path("result").path("number").asInt() == 12, "issue created: " + issueRes);
        } finally {
            ApiClient.secretLookup = oldLookup;
            ApiClient.transport = oldTransport;
            GitHubTool.config = oldConfig;
        }
    }

    static void firecrawlTests() throws Exception {
        var oldLookup = ApiClient.secretLookup;
        var oldTransport = ApiClient.transport;
        var oldConfig = FirecrawlTool.config;
        try {
            FirecrawlTool.config = PluginConfig.load(TOOLS.resolve("tool-firecrawl/plugin.json").toString());
            ApiClient.secretLookup = (k, s) -> "FIRECRAWL_API_KEY".equals(k) ? "fc-test-key" : null;

            JsonNode ssrf = invoke(FirecrawlTool::handle, "tool.firecrawl.scrape", "{\"url\":\"http://127.0.0.1:8080/secret\"}");
            check("capability.error".equals(ssrf.path("type").asText()) && ssrf.path("reason").asText().contains("local or private"),
                    "SSRF blocked: " + ssrf);

            JsonNode badExtract = invoke(FirecrawlTool::handle, "tool.firecrawl.extract",
                    "{\"urls\":[\"http://10.0.0.1/x\"],\"prompt\":\"extract\"}");
            check("capability.error".equals(badExtract.path("type").asText()), "SSRF blocked in extract");

            ApiClient.transport = (method, uri, headers, body, timeout, maxBytes) -> {
                check("Bearer fc-test-key".equals(headers.get("Authorization")), "Firecrawl bearer header");
                String path = uri.getPath();
                if ("POST".equals(method) && path.equals("/v1/scrape")) {
                    return okJson("{\"success\":true,\"data\":{\"markdown\":\"# Public Page\",\"metadata\":{\"sourceURL\":\"https://example.com\",\"title\":\"Example\",\"statusCode\":200}}}");
                }
                if ("POST".equals(method) && path.equals("/v1/map")) {
                    return okJson("{\"success\":true,\"links\":[\"https://example.com/a\",\"https://example.com/b\"]}");
                }
                if ("POST".equals(method) && path.equals("/v1/crawl")) {
                    return okJson("{\"success\":true,\"id\":\"job-123\"}");
                }
                if ("GET".equals(method) && path.equals("/v1/crawl/job-123")) {
                    return okJson("{\"id\":\"job-123\",\"status\":\"completed\",\"total\":1,\"completed\":1,\"data\":[{\"markdown\":\"Crawled body\",\"metadata\":{\"sourceURL\":\"https://example.com\",\"title\":\"Home\"}}]}");
                }
                if ("POST".equals(method) && path.equals("/v1/extract")) {
                    return okJson("{\"success\":true,\"status\":\"completed\",\"data\":{\"price\":99}}");
                }
                throw new AssertionError("unexpected Firecrawl call: " + method + " " + uri);
            };

            JsonNode scrape = invoke(FirecrawlTool::handle, "tool.firecrawl.scrape", "{\"url\":\"https://example.com\"}");
            check("# Public Page".equals(scrape.path("result").path("markdown").asText()), "scrape: " + scrape);

            JsonNode map = invoke(FirecrawlTool::handle, "tool.firecrawl.map", "{\"url\":\"https://example.com\",\"limit\":5}");
            check(map.path("result").path("count").asInt() == 2, "map count: " + map);

            JsonNode crawl = invoke(FirecrawlTool::handle, "tool.firecrawl.crawl", "{\"op\":\"wait\",\"url\":\"https://example.com\"}");
            check("completed".equals(crawl.path("result").path("status").asText()), "crawl wait: " + crawl);
            check("Crawled body".equals(crawl.path("result").path("pages").get(0).path("markdown").asText()), "crawl body");

            JsonNode extract = invoke(FirecrawlTool::handle, "tool.firecrawl.extract",
                    "{\"urls\":[\"https://example.com/*\"],\"prompt\":\"price\"}");
            check(extract.path("result").path("data").path("price").asInt() == 99, "extract data: " + extract);
        } finally {
            ApiClient.secretLookup = oldLookup;
            ApiClient.transport = oldTransport;
            FirecrawlTool.config = oldConfig;
        }
    }

    static void postgresTests() throws Exception {
        var oldLookup = PostgresTool.secretLookup;
        var oldOpener = PostgresTool.opener;
        var oldConfig = PostgresTool.config;
        try {
            PostgresTool.config = PluginConfig.load(TOOLS.resolve("tool-postgres/plugin.json").toString());

            PostgresTool.ParsedDsn d1 = PostgresTool.parseDsn("postgresql://alice:s%40cret@db.example.com:5433/mydb", "require");
            check("jdbc:postgresql://db.example.com:5433/mydb?sslmode=require".equals(d1.jdbcUrl()), "jdbcUrl: " + d1.jdbcUrl());
            check("alice".equals(d1.user()) && "s@cret".equals(d1.password()), "decoded credentials");

            PostgresTool.requireReadOnlySql("SELECT id, name FROM users WHERE note = 'a;b'");
            PostgresTool.requireReadOnlySql("/* comment */ WITH cte AS (SELECT 1) SELECT * FROM cte;");
            PostgresTool.requireReadOnlySql("SELECT $$hello; DELETE FROM x$$ AS val");
            expect(IllegalArgumentException.class, () -> PostgresTool.requireReadOnlySql("DELETE FROM users"), "DELETE blocked");
            expect(IllegalArgumentException.class, () -> PostgresTool.requireReadOnlySql("SELECT 1; DROP TABLE users"), "multi-stmt blocked");
            expect(IllegalArgumentException.class, () -> PostgresTool.requireReadOnlySql("EXPLAIN ANALYZE DELETE FROM users"), "EXPLAIN ANALYZE DELETE blocked");

            PostgresTool.secretLookup = (k, s) -> null;
            JsonNode missingErr = invoke(PostgresTool::handle, "tool.postgres.schema", "{\"op\":\"tables\"}");
            check("capability.error".equals(missingErr.path("type").asText()) && missingErr.path("reason").asText().contains("POSTGRES_URL"),
                    "missing secret: " + missingErr);

            PostgresTool.secretLookup = (k, s) -> "POSTGRES_URL".equals(k) ? "postgresql://u:p@db.example.com:5432/app" : null;
            List<String> recordedSql = new ArrayList<>();
            PostgresTool.opener = (dsn, timeout) -> fakeConnection(recordedSql);

            JsonNode q = invoke(PostgresTool::handle, "tool.postgres.query", "{\"sql\":\"SELECT id, name FROM items WHERE id = ?\",\"params\":[\"7\"]}");
            check(q.path("result").path("rowCount").asInt() == 1, "query rowCount: " + q);
            check("sample".equals(q.path("result").path("rows").get(0).path("name").asText()), "query row value");
            check(recordedSql.stream().anyMatch(s -> s.equals("SET TRANSACTION READ ONLY")), "READ ONLY enforced");

            JsonNode ex = invoke(PostgresTool::handle, "tool.postgres.execute", "{\"sql\":\"UPDATE items SET name = ? WHERE id = ?\",\"params\":[\"new\",\"7\"]}");
            check(ex.path("result").path("affectedRows").asInt() == 2, "execute affectedRows: " + ex);
        } finally {
            PostgresTool.secretLookup = oldLookup;
            PostgresTool.opener = oldOpener;
            PostgresTool.config = oldConfig;
        }
    }

    static void obsidianTests() throws Exception {
        var oldOverride = ObsidianTool.vaultOverride;
        var oldConfig = ObsidianTool.config;
        Path vault = Files.createTempDirectory("obsidian-vault");
        try {
            ObsidianTool.config = PluginConfig.load(TOOLS.resolve("tool-obsidian/plugin.json").toString());
            ObsidianTool.vaultOverride = vault;

            JsonNode trav = invoke(ObsidianTool::handle, "tool.obsidian.read", "{\"path\":\"../../etc/passwd\"}");
            check("capability.error".equals(trav.path("type").asText()), "traversal blocked: " + trav);
            JsonNode hidden = invoke(ObsidianTool::handle, "tool.obsidian.list", "{\"folder\":\".obsidian\"}");
            check("capability.error".equals(hidden.path("type").asText()), ".obsidian blocked: " + hidden);

            JsonNode c1 = invoke(ObsidianTool::handle, "tool.obsidian.write",
                    "{\"op\":\"create\",\"path\":\"Projects/MK8\",\"content\":\"# MK8\\nSee [[Architecture]] #java\",\"frontmatter\":{\"title\":\"MK8 Note\",\"tags\":[\"kernel\"]}}");
            check("Projects/MK8.md".equals(c1.path("result").path("path").asText()), "created MK8: " + c1);

            JsonNode dup = invoke(ObsidianTool::handle, "tool.obsidian.write",
                    "{\"op\":\"create\",\"path\":\"Projects/MK8.md\",\"content\":\"dup\"}");
            check("capability.error".equals(dup.path("type").asText()), "overwrite=false refuses existing");

            invoke(ObsidianTool::handle, "tool.obsidian.write",
                    "{\"op\":\"create\",\"path\":\"Architecture.md\",\"content\":\"Layers and [[Projects/MK8|MK8]]\"}");

            JsonNode list = invoke(ObsidianTool::handle, "tool.obsidian.list", "{\"tag\":\"java\"}");
            check(list.path("result").path("count").asInt() == 1, "tag filter count: " + list);

            JsonNode search = invoke(ObsidianTool::handle, "tool.obsidian.search", "{\"query\":\"Architecture\"}");
            check(search.path("result").path("count").asInt() == 2, "search matches: " + search);

            JsonNode read = invoke(ObsidianTool::handle, "tool.obsidian.read", "{\"path\":\"Architecture\"}");
            check("Architecture".equals(read.path("result").path("title").asText()), "title");
            check(read.path("result").path("backlinks").toString().contains("Projects/MK8.md"), "backlinks: " + read);

            JsonNode daily = invoke(ObsidianTool::handle, "tool.obsidian.write",
                    "{\"op\":\"daily_append\",\"content\":\"- Checked all tests\"}");
            check(daily.path("result").path("path").asText().startsWith("Daily/"), "daily path: " + daily);
        } finally {
            ObsidianTool.vaultOverride = oldOverride;
            ObsidianTool.config = oldConfig;
            RegistryClient.deleteTree(vault);
        }
    }

    static void cloudflareTests() throws Exception {
        var oldLookup = ApiClient.secretLookup;
        var oldTransport = ApiClient.transport;
        var oldConfig = CloudflareTool.config;
        try {
            CloudflareTool.config = PluginConfig.load(TOOLS.resolve("tool-cloudflare/plugin.json").toString());
            ApiClient.secretLookup = (k, s) -> "CLOUDFLARE_API_TOKEN".equals(k) ? "cf-tok-123" : null;
            ApiClient.transport = (method, uri, headers, body, timeout, maxBytes) -> {
                check("Bearer cf-tok-123".equals(headers.get("Authorization")), "CF bearer header");
                String p = uri.getPath();
                if ("GET".equals(method) && p.equals("/client/v4/zones")) {
                    return okJson("{\"success\":true,\"result\":[{\"id\":\"z1\",\"name\":\"example.com\",\"status\":\"active\",\"paused\":false,\"plan\":{\"name\":\"Free\"}}]}");
                }
                if ("GET".equals(method) && p.equals("/client/v4/zones/z1/dns_records")) {
                    return okJson("{\"success\":true,\"result\":[{\"id\":\"r1\",\"type\":\"A\",\"name\":\"api.example.com\",\"content\":\"1.2.3.4\",\"ttl\":1,\"proxied\":true}]}");
                }
                if ("GET".equals(method) && p.equals("/client/v4/accounts/acc1/storage/kv/namespaces/ns1/values/cfg")) {
                    return new ApiClient.HttpResult(200, Map.of(), "{\"flag\":true}".getBytes(StandardCharsets.UTF_8));
                }
                if ("POST".equals(method) && p.equals("/client/v4/zones/z1/dns_records")) {
                    return okJson("{\"success\":true,\"result\":{\"id\":\"r2\",\"name\":\"new.example.com\",\"type\":\"CNAME\"}}");
                }
                if ("POST".equals(method) && p.equals("/client/v4/zones/z1/purge_cache")) {
                    return okJson("{\"success\":true,\"result\":{\"id\":\"z1\"}}");
                }
                throw new AssertionError("unexpected CF call: " + method + " " + uri);
            };

            JsonNode zones = invoke(CloudflareTool::handle, "tool.cloudflare.zones", "{\"op\":\"list\"}");
            check("example.com".equals(zones.path("result").path("zones").get(0).path("name").asText()), "zones: " + zones);

            JsonNode dns = invoke(CloudflareTool::handle, "tool.cloudflare.dns", "{\"op\":\"list\",\"zoneId\":\"z1\"}");
            check("1.2.3.4".equals(dns.path("result").path("records").get(0).path("content").asText()), "dns: " + dns);

            JsonNode kv = invoke(CloudflareTool::handle, "tool.cloudflare.workers",
                    "{\"op\":\"kv_get\",\"accountId\":\"acc1\",\"namespaceId\":\"ns1\",\"key\":\"cfg\"}");
            check(kv.path("result").path("value").asText().contains("flag"), "kv_get: " + kv);

            JsonNode dnsW = invoke(CloudflareTool::handle, "tool.cloudflare.dns_write",
                    "{\"op\":\"create\",\"zoneId\":\"z1\",\"type\":\"CNAME\",\"name\":\"new.example.com\",\"content\":\"target.example.com\"}");
            check("r2".equals(dnsW.path("result").path("id").asText()), "dns_write: " + dnsW);

            JsonNode purge = invoke(CloudflareTool::handle, "tool.cloudflare.cache_purge",
                    "{\"zoneId\":\"z1\",\"files\":[\"https://example.com/app.js\"]}");
            check("z1".equals(purge.path("result").path("id").asText()), "cache_purge: " + purge);
        } finally {
            ApiClient.secretLookup = oldLookup;
            ApiClient.transport = oldTransport;
            CloudflareTool.config = oldConfig;
        }
    }

    static void railwayTests() throws Exception {
        var oldLookup = ApiClient.secretLookup;
        var oldTransport = ApiClient.transport;
        var oldConfig = RailwayTool.config;
        try {
            RailwayTool.config = PluginConfig.load(TOOLS.resolve("tool-railway/plugin.json").toString());
            ApiClient.secretLookup = (k, s) -> "RAILWAY_TOKEN".equals(k) ? "rw-tok-123" : null;
            ApiClient.transport = (method, uri, headers, body, timeout, maxBytes) -> {
                check("Bearer rw-tok-123".equals(headers.get("Authorization")), "Railway bearer header");
                JsonNode req = KernelEvent.MAPPER.readTree(new String(body, StandardCharsets.UTF_8));
                String q = req.path("query").asText("");
                if (q.contains("projects(")) {
                    return okJson("{\"data\":{\"projects\":{\"edges\":[{\"node\":{\"id\":\"p1\",\"name\":\"mk8-api\"}}]}}}");
                }
                if (q.contains("deploymentLogs(")) {
                    return okJson("{\"data\":{\"deploymentLogs\":[{\"timestamp\":\"t1\",\"severity\":\"INFO\",\"message\":\"Server listening\"}]}}");
                }
                if (q.contains("variables(")) {
                    return okJson("{\"data\":{\"variables\":{\"DB_PASS\":\"super-secret-value\",\"PORT\":\"8080\"}}}");
                }
                if (q.contains("deploymentRedeploy(")) {
                    return okJson("{\"data\":{\"deploymentRedeploy\":{\"id\":\"d1\",\"status\":\"DEPLOYING\"}}}");
                }
                throw new AssertionError("unexpected Railway GraphQL: " + q);
            };

            JsonNode projs = invoke(RailwayTool::handle, "tool.railway.projects", "{\"op\":\"list\"}");
            check("mk8-api".equals(projs.path("result").path("projects").get(0).path("name").asText()), "projects: " + projs);

            JsonNode logs = invoke(RailwayTool::handle, "tool.railway.deployments", "{\"op\":\"logs\",\"deploymentId\":\"d1\"}");
            check("Server listening".equals(logs.path("result").path("logs").get(0).path("message").asText()), "logs: " + logs);

            JsonNode vars = invoke(RailwayTool::handle, "tool.railway.variables", "{\"projectId\":\"p1\",\"environmentId\":\"e1\"}");
            check("***".equals(vars.path("result").path("variables").path("DB_PASS").asText()), "masked secret: " + vars);
            check(!vars.toString().contains("super-secret-value"), "secret value never leaked");

            JsonNode redep = invoke(RailwayTool::handle, "tool.railway.deploy_control", "{\"op\":\"redeploy\",\"deploymentId\":\"d1\"}");
            check("DEPLOYING".equals(redep.path("result").path("data").path("deploymentRedeploy").path("status").asText()), "redeploy: " + redep);
        } finally {
            ApiClient.secretLookup = oldLookup;
            ApiClient.transport = oldTransport;
            RailwayTool.config = oldConfig;
        }
    }

    static void context7Tests() throws Exception {
        var oldLookup = ApiClient.secretLookup;
        var oldTransport = ApiClient.transport;
        var oldConfig = Context7Tool.config;
        try {
            Context7Tool.config = PluginConfig.load(TOOLS.resolve("tool-context7/plugin.json").toString());
            ApiClient.secretLookup = (k, s) -> "CONTEXT7_API_KEY".equals(k) ? "c7-tok-123" : null;

            JsonNode ssrf = invoke(Context7Tool::handle, "tool.context7.docs",
                    "{\"op\":\"fetch\",\"url\":\"http://127.0.0.1:8080/internal\"}");
            check("capability.error".equals(ssrf.path("type").asText())
                    && ssrf.path("reason").asText().contains("local or private"), "SSRF blocked: " + ssrf);

            ApiClient.transport = (method, uri, headers, body, timeout, maxBytes) -> {
                check("Bearer c7-tok-123".equals(headers.get("Authorization")), "Context7 bearer header");
                String path = uri.getPath();
                if ("GET".equals(method) && path.equals("/api/v2/libs/search")) {
                    return okJson("{\"results\":[{\"id\":\"/vercel/next.js\",\"title\":\"Next.js\",\"description\":\"React framework\",\"totalSnippets\":5000,\"trustScore\":90.5,\"versions\":[\"v15\"]}]}");
                }
                if ("GET".equals(method) && path.equals("/api/v3/search")) {
                    return okJson("{\"codeSnippets\":[{\"libraryId\":\"/vercel/next.js\",\"codeTitle\":\"Route Handler\",\"sourceUrl\":\"https://nextjs.org/docs\",\"codeList\":[{\"code\":\"export async function GET() {}\"}]}],\"infoSnippets\":[{\"libraryId\":\"/vercel/next.js\",\"content\":\"Use Web Request/Response\"}]}");
                }
                if ("GET".equals(method) && path.equals("/api/v2/context")) {
                    return okJson("{\"codeSnippets\":[{\"codeTitle\":\"App Router\",\"sourceUrl\":\"https://nextjs.org/app\",\"codeList\":[{\"code\":\"// app page\"}]}]}");
                }
                if ("GET".equals(method) && path.equals("/api/v3/fetch")) {
                    if (uri.getRawQuery().contains("missing")) return new ApiClient.HttpResult(404, Map.of(), "{}".getBytes(StandardCharsets.UTF_8));
                    return new ApiClient.HttpResult(200, Map.of("Content-Type", List.of("text/markdown")), "# Fetched Doc\nHello".getBytes(StandardCharsets.UTF_8));
                }
                throw new AssertionError("unexpected Context7 call: " + method + " " + uri);
            };

            JsonNode lib = invoke(Context7Tool::handle, "tool.context7.resolve",
                    "{\"libraryName\":\"nextjs\",\"query\":\"app router\"}");
            check("/vercel/next.js".equals(lib.path("result").path("libraries").get(0).path("id").asText()), "resolve: " + lib);

            JsonNode search = invoke(Context7Tool::handle, "tool.context7.docs",
                    "{\"op\":\"search\",\"query\":\"route handler\"}");
            check("Route Handler".equals(search.path("result").path("codeSnippets").get(0).path("title").asText()), "search: " + search);

            JsonNode ctx = invoke(Context7Tool::handle, "tool.context7.docs",
                    "{\"op\":\"context\",\"libraryId\":\"/vercel/next.js\",\"query\":\"app\"}");
            check("App Router".equals(ctx.path("result").path("codeSnippets").get(0).path("title").asText()), "context: " + ctx);

            JsonNode fetched = invoke(Context7Tool::handle, "tool.context7.docs",
                    "{\"op\":\"fetch\",\"url\":\"https://nextjs.org/docs\"}");
            check(fetched.path("result").path("content").asText().contains("# Fetched Doc"), "fetch: " + fetched);

            JsonNode notFound = invoke(Context7Tool::handle, "tool.context7.docs",
                    "{\"op\":\"fetch\",\"url\":\"https://nextjs.org/missing\"}");
            check(!notFound.path("result").path("found").asBoolean(true), "404 handled cleanly: " + notFound);
        } finally {
            ApiClient.secretLookup = oldLookup;
            ApiClient.transport = oldTransport;
            Context7Tool.config = oldConfig;
        }
    }

    static void sqliteTests() throws Exception {
        var oldConfig = SqliteTool.config;
        String relDb = "_test-sqlite-" + System.currentTimeMillis() + ".sqlite";
        String relCsvIn = "_test-sqlite-in-" + System.currentTimeMillis() + ".csv";
        String relCsvOut = "_test-sqlite-out-" + System.currentTimeMillis() + ".csv";
        String relJsonOut = "_test-sqlite-out-" + System.currentTimeMillis() + ".json";
        Path dbFile = Workspace.ROOT.resolve(relDb);
        Path csvInFile = Workspace.ROOT.resolve(relCsvIn);
        Path csvOutFile = Workspace.ROOT.resolve(relCsvOut);
        Path jsonOutFile = Workspace.ROOT.resolve(relJsonOut);
        Files.createDirectories(Workspace.ROOT);
        try {
            SqliteTool.config = PluginConfig.load(TOOLS.resolve("tool-sqlite/plugin.json").toString());

            JsonNode esc = invoke(SqliteTool::handle, "tool.sqlite.schema",
                    "{\"op\":\"tables\",\"database\":\"../escape.db\"}");
            check("capability.error".equals(esc.path("type").asText()), "escape rejected: " + esc);

            JsonNode badExt = invoke(SqliteTool::handle, "tool.sqlite.query",
                    "{\"database\":\"notes.txt\",\"sql\":\"SELECT 1\"}");
            check("capability.error".equals(badExt.path("type").asText()), "bad ext rejected: " + badExt);

            JsonNode mutQuery = invoke(SqliteTool::handle, "tool.sqlite.query",
                    "{\"database\":\"" + relDb + "\",\"sql\":\"DELETE FROM items\"}");
            check("capability.error".equals(mutQuery.path("type").asText())
                    && mutQuery.path("reason").asText().contains("read-only"), "read-only guard: " + mutQuery);

            JsonNode ddl = invoke(SqliteTool::handle, "tool.sqlite.execute",
                    "{\"database\":\"" + relDb + "\",\"sql\":\"CREATE TABLE items (id INTEGER PRIMARY KEY, name TEXT NOT NULL)\"}");
            check("capability.result".equals(ddl.path("type").asText()), "DDL execute: " + ddl);
            check("workspace.file.updated".equals(ddl.path("_events").get(0).asText()), "workspace.file.updated announced: " + ddl);

            JsonNode ins = invoke(SqliteTool::handle, "tool.sqlite.execute",
                    "{\"database\":\"" + relDb + "\",\"sql\":\"INSERT INTO items (id, name) VALUES (?, ?)\",\"params\":[\"1\",\"widget\"]}");
            check(ins.path("result").path("affectedRows").asInt() == 1, "INSERT rows: " + ins);

            JsonNode tables = invoke(SqliteTool::handle, "tool.sqlite.schema",
                    "{\"op\":\"tables\",\"database\":\"" + relDb + "\"}");
            check("items".equals(tables.path("result").path("rows").get(0).path("name").asText()), "schema tables: " + tables);

            JsonNode desc = invoke(SqliteTool::handle, "tool.sqlite.schema",
                    "{\"op\":\"describe\",\"database\":\"" + relDb + "\",\"table\":\"items\"}");
            check(desc.path("result").path("rowCount").asInt() == 2, "schema describe: " + desc);

            JsonNode sel = invoke(SqliteTool::handle, "tool.sqlite.query",
                    "{\"database\":\"" + relDb + "\",\"sql\":\"SELECT id, name FROM items WHERE id = ?\",\"params\":[\"1\"]}");
            check("widget".equals(sel.path("result").path("rows").get(0).path("name").asText()), "SELECT row: " + sel);

            JsonNode expCsv = invoke(SqliteTool::handle, "tool.sqlite.export",
                    "{\"database\":\"" + relDb + "\",\"sql\":\"SELECT id, name FROM items\",\"output\":\"" + relCsvOut + "\"}");
            check(expCsv.path("result").path("rowCount").asInt() == 1 && Files.readString(csvOutFile).contains("widget"), "CSV export: " + expCsv);

            JsonNode expJson = invoke(SqliteTool::handle, "tool.sqlite.export",
                    "{\"database\":\"" + relDb + "\",\"sql\":\"SELECT id, name FROM items\",\"output\":\"" + relJsonOut + "\"}");
            check("json".equals(expJson.path("result").path("format").asText()) && Files.readString(jsonOutFile).contains("widget"), "JSON export: " + expJson);

            Files.writeString(csvInFile, "sku,amount\nA-1,19.90\nB-2,5.00\n", StandardCharsets.UTF_8);
            JsonNode imp = invoke(SqliteTool::handle, "tool.sqlite.import_csv",
                    "{\"database\":\"" + relDb + "\",\"file\":\"" + relCsvIn + "\",\"table\":\"ledger\"}");
            check(imp.path("result").path("rowsImported").asInt() == 2, "CSV import: " + imp);

            JsonNode badTbl = invoke(SqliteTool::handle, "tool.sqlite.import_csv",
                    "{\"database\":\"" + relDb + "\",\"file\":\"" + relCsvIn + "\",\"table\":\"bad;DROP TABLE\"}");
            check("capability.error".equals(badTbl.path("type").asText()), "SQL identifier guard: " + badTbl);

            JsonNode pragmaBlocked = invoke(SqliteTool::handle, "tool.sqlite.query",
                    "{\"database\":\"" + relDb + "\",\"sql\":\"PRAGMA table_info(items)\"}");
            check("capability.error".equals(pragmaBlocked.path("type").asText()), "PRAGMA blocked on query: " + pragmaBlocked);
        } finally {
            SqliteTool.config = oldConfig;
            Files.deleteIfExists(dbFile);
            Files.deleteIfExists(csvInFile);
            Files.deleteIfExists(csvOutFile);
            Files.deleteIfExists(jsonOutFile);
        }
    }

    static void linearTests() throws Exception {
        var oldLookup = ApiClient.secretLookup;
        var oldTransport = ApiClient.transport;
        var oldConfig = LinearTool.config;
        try {
            LinearTool.config = PluginConfig.load(TOOLS.resolve("tool-linear/plugin.json").toString());
            ApiClient.secretLookup = (k, s) -> "LINEAR_API_KEY".equals(k) ? "lin_api_test_123" : null;
            ApiClient.transport = (method, uri, headers, body, timeout, maxBytes) -> {
                check("lin_api_test_123".equals(headers.get("Authorization")), "Linear raw API key header: " + headers.get("Authorization"));
                JsonNode req = KernelEvent.MAPPER.readTree(new String(body, StandardCharsets.UTF_8));
                String q = req.path("query").asText("");
                if (q.contains("teams(")) {
                    return okJson("{\"data\":{\"teams\":{\"nodes\":[{\"id\":\"t1\",\"key\":\"ENG\",\"name\":\"Engineering\"}]}}}");
                }
                if (q.contains("searchIssues(")) {
                    return okJson("{\"data\":{\"searchIssues\":{\"nodes\":[{\"id\":\"i1\",\"identifier\":\"ENG-10\",\"title\":\"Fix CI\"}]}}}");
                }
                if (q.contains("issue(id:")) {
                    return okJson("{\"data\":{\"issue\":{\"id\":\"i1\",\"identifier\":\"ENG-10\",\"title\":\"Fix CI\",\"description\":\"Details\"}}}");
                }
                if (q.contains("issueCreate(")) {
                    return okJson("{\"data\":{\"issueCreate\":{\"success\":true,\"issue\":{\"id\":\"i2\",\"identifier\":\"ENG-11\",\"title\":\"New Task\"}}}}");
                }
                throw new AssertionError("unexpected Linear GraphQL: " + q);
            };

            JsonNode teams = invoke(LinearTool::handle, "tool.linear.teams", "{\"op\":\"list\"}");
            check("ENG".equals(teams.path("result").path("teams").get(0).path("key").asText()), "teams: " + teams);

            JsonNode search = invoke(LinearTool::handle, "tool.linear.issues", "{\"op\":\"search\",\"query\":\"CI\"}");
            check("ENG-10".equals(search.path("result").path("issues").get(0).path("identifier").asText()), "search: " + search);

            JsonNode get = invoke(LinearTool::handle, "tool.linear.issues", "{\"op\":\"get\",\"issueId\":\"ENG-10\"}");
            check("Details".equals(get.path("result").path("issue").path("description").asText()), "get issue: " + get);

            JsonNode created = invoke(LinearTool::handle, "tool.linear.issue_write",
                    "{\"op\":\"create\",\"teamId\":\"t1\",\"title\":\"New Task\",\"priority\":2}");
            check("ENG-11".equals(created.path("result").path("result").path("issue").path("identifier").asText()), "create: " + created);
        } finally {
            ApiClient.secretLookup = oldLookup;
            ApiClient.transport = oldTransport;
            LinearTool.config = oldConfig;
        }
    }

    static void todoistTests() throws Exception {
        var oldLookup = ApiClient.secretLookup;
        var oldTransport = ApiClient.transport;
        var oldConfig = TodoistTool.config;
        try {
            TodoistTool.config = PluginConfig.load(TOOLS.resolve("tool-todoist/plugin.json").toString());
            ApiClient.secretLookup = (k, s) -> "TODOIST_API_TOKEN".equals(k) ? "td-tok-123" : null;
            ApiClient.transport = (method, uri, headers, body, timeout, maxBytes) -> {
                check("Bearer td-tok-123".equals(headers.get("Authorization")), "Todoist bearer header");
                String path = uri.getPath();
                if ("GET".equals(method) && path.equals("/api/v1/projects")) {
                    return okJson("{\"results\":[{\"id\":\"p1\",\"name\":\"Inbox\"}],\"next_cursor\":\"cur-2\"}");
                }
                if ("GET".equals(method) && path.equals("/api/v1/tasks")) {
                    return okJson("{\"results\":[{\"id\":\"t1\",\"content\":\"Buy coffee\",\"priority\":4}]}");
                }
                if ("POST".equals(method) && path.equals("/api/v1/tasks")) {
                    return okJson("{\"id\":\"t2\",\"content\":\"Ship plugin\"}");
                }
                if ("POST".equals(method) && path.equals("/api/v1/tasks/t2/close")) {
                    return new ApiClient.HttpResult(204, Map.of(), new byte[0]);
                }
                throw new AssertionError("unexpected Todoist call: " + method + " " + uri);
            };

            JsonNode projs = invoke(TodoistTool::handle, "tool.todoist.projects", "{\"op\":\"list\"}");
            check("Inbox".equals(projs.path("result").path("items").get(0).path("name").asText()), "projects: " + projs);
            check("cur-2".equals(projs.path("result").path("nextCursor").asText()), "cursor preserved: " + projs);

            JsonNode tasks = invoke(TodoistTool::handle, "tool.todoist.tasks", "{\"op\":\"list\"}");
            check("Buy coffee".equals(tasks.path("result").path("tasks").get(0).path("content").asText()), "tasks: " + tasks);

            JsonNode created = invoke(TodoistTool::handle, "tool.todoist.task_write",
                    "{\"op\":\"create\",\"content\":\"Ship plugin\",\"dueString\":\"today\",\"labels\":[\"work\"]}");
            check("t2".equals(created.path("result").path("task").path("id").asText()), "create: " + created);

            JsonNode closed = invoke(TodoistTool::handle, "tool.todoist.task_write",
                    "{\"op\":\"close\",\"taskId\":\"t2\"}");
            check("completed".equals(closed.path("result").path("status").asText()), "close: " + closed);
        } finally {
            ApiClient.secretLookup = oldLookup;
            ApiClient.transport = oldTransport;
            TodoistTool.config = oldConfig;
        }
    }

    static void sentryTests() throws Exception {
        var oldLookup = ApiClient.secretLookup;
        var oldTransport = ApiClient.transport;
        var oldConfig = SentryTool.config;
        try {
            SentryTool.config = PluginConfig.load(TOOLS.resolve("tool-sentry/plugin.json").toString());
            ApiClient.secretLookup = (k, s) -> "SENTRY_AUTH_TOKEN".equals(k) ? "sn-tok-123" : null;
            ApiClient.transport = (method, uri, headers, body, timeout, maxBytes) -> {
                check("Bearer sn-tok-123".equals(headers.get("Authorization")), "Sentry bearer header");
                String path = uri.getPath();
                if ("GET".equals(method) && path.equals("/api/0/organizations/")) {
                    return okJson("[{\"slug\":\"acme\",\"name\":\"Acme\",\"status\":{\"id\":\"active\"}}]");
                }
                if ("GET".equals(method) && path.equals("/api/0/projects/acme/web/issues/")) {
                    return okJson("[{\"id\":\"901\",\"shortId\":\"WEB-1\",\"title\":\"NullPointerException\",\"status\":\"unresolved\"}]");
                }
                if ("GET".equals(method) && path.equals("/api/0/organizations/acme/issues/901/events/latest/")) {
                    return okJson("{\"eventID\":\"ev1\",\"title\":\"NullPointerException\",\"entries\":[{\"type\":\"exception\",\"data\":{\"values\":[{\"type\":\"NullPointerException\",\"value\":\"cfg is null\",\"stacktrace\":{\"frames\":[{\"filename\":\"App.java\",\"function\":\"run\",\"lineNo\":42,\"inApp\":true}]}}]}}]}");
                }
                if ("PUT".equals(method) && path.equals("/api/0/organizations/acme/issues/901/")) {
                    return okJson("{\"id\":\"901\",\"status\":\"resolved\"}");
                }
                throw new AssertionError("unexpected Sentry call: " + method + " " + uri);
            };

            JsonNode orgs = invoke(SentryTool::handle, "tool.sentry.projects", "{\"op\":\"organizations\"}");
            check("acme".equals(orgs.path("result").path("organizations").get(0).path("slug").asText()), "orgs: " + orgs);

            JsonNode list = invoke(SentryTool::handle, "tool.sentry.issues", "{\"op\":\"list\",\"org\":\"acme\",\"project\":\"web\"}");
            check("WEB-1".equals(list.path("result").path("issues").get(0).path("shortId").asText()), "issues: " + list);

            JsonNode latest = invoke(SentryTool::handle, "tool.sentry.issues", "{\"op\":\"latest_event\",\"org\":\"acme\",\"issueId\":\"901\"}");
            check("App.java".equals(latest.path("result").path("event").path("exceptions").get(0).path("frames").get(0).path("filename").asText()), "stacktrace: " + latest);

            JsonNode res = invoke(SentryTool::handle, "tool.sentry.issue_write", "{\"op\":\"resolve\",\"org\":\"acme\",\"issueId\":\"901\"}");
            check("resolved".equals(res.path("result").path("status").asText()), "resolve: " + res);
        } finally {
            ApiClient.secretLookup = oldLookup;
            ApiClient.transport = oldTransport;
            SentryTool.config = oldConfig;
        }
    }

    static void notionTests() throws Exception {
        var oldLookup = ApiClient.secretLookup;
        var oldTransport = ApiClient.transport;
        var oldConfig = NotionTool.config;
        try {
            NotionTool.config = PluginConfig.load(TOOLS.resolve("tool-notion/plugin.json").toString());
            ApiClient.secretLookup = (k, s) -> "NOTION_TOKEN".equals(k) ? "ntn-test-123" : null;
            ApiClient.transport = (method, uri, headers, body, timeout, maxBytes) -> {
                check("Bearer ntn-test-123".equals(headers.get("Authorization")), "Notion bearer header");
                check("2025-09-03".equals(headers.get("Notion-Version")), "Notion-Version header");
                String path = uri.getPath();
                if ("POST".equals(method) && path.equals("/v1/search")) {
                    return okJson("{\"results\":[{\"id\":\"pg-1\",\"object\":\"page\",\"url\":\"https://notion.so/pg1\",\"properties\":{\"title\":{\"type\":\"title\",\"title\":[{\"plain_text\":\"Roadmap\"}]}}}],\"has_more\":false}");
                }
                if ("GET".equals(method) && path.equals("/v1/pages/pg-1")) {
                    return okJson("{\"id\":\"pg-1\",\"object\":\"page\",\"url\":\"https://notion.so/pg1\",\"properties\":{\"title\":{\"type\":\"title\",\"title\":[{\"plain_text\":\"Roadmap\"}]}}}");
                }
                if ("GET".equals(method) && path.equals("/v1/blocks/pg-1/children")) {
                    return okJson("{\"results\":[{\"type\":\"heading_1\",\"heading_1\":{\"rich_text\":[{\"plain_text\":\"Goals\"}]}},{\"type\":\"to_do\",\"to_do\":{\"checked\":true,\"rich_text\":[{\"plain_text\":\"Ship tools\"}]}}],\"has_more\":false}");
                }
                if ("GET".equals(method) && path.equals("/v1/databases/db-1")) {
                    return okJson("{\"id\":\"db-1\",\"data_sources\":[{\"id\":\"ds-1\"}]}");
                }
                if ("POST".equals(method) && path.equals("/v1/data_sources/ds-1/query")) {
                    return okJson("{\"results\":[{\"id\":\"row-1\",\"object\":\"page\",\"properties\":{\"Name\":{\"type\":\"title\",\"title\":[{\"plain_text\":\"Row 1\"}]}}}],\"has_more\":false}");
                }
                if ("POST".equals(method) && path.equals("/v1/pages")) {
                    return okJson("{\"id\":\"pg-2\",\"object\":\"page\",\"properties\":{\"title\":{\"type\":\"title\",\"title\":[{\"plain_text\":\"Created Page\"}]}}}");
                }
                if ("PATCH".equals(method) && path.equals("/v1/blocks/pg-1/children")) {
                    return okJson("{\"results\":[{\"id\":\"b1\"}]}");
                }
                throw new AssertionError("unexpected Notion call: " + method + " " + uri);
            };

            JsonNode search = invoke(NotionTool::handle, "tool.notion.search", "{\"query\":\"Roadmap\"}");
            check("Roadmap".equals(search.path("result").path("results").get(0).path("title").asText()), "search: " + search);

            JsonNode read = invoke(NotionTool::handle, "tool.notion.pages", "{\"op\":\"read\",\"pageId\":\"pg-1\"}");
            String md = read.path("result").path("markdown").asText();
            check(md.contains("# Goals") && md.contains("- [x] Ship tools"), "markdown blocks: " + md);

            JsonNode qds = invoke(NotionTool::handle, "tool.notion.pages", "{\"op\":\"query_data_source\",\"databaseId\":\"db-1\"}");
            check("Row 1".equals(qds.path("result").path("results").get(0).path("title").asText()), "data_source resolve+query: " + qds);

            JsonNode created = invoke(NotionTool::handle, "tool.notion.page_write",
                    "{\"op\":\"create\",\"parentPageId\":\"pg-1\",\"title\":\"Created Page\",\"content\":\"# Hi\\n- item\"}");
            check("pg-2".equals(created.path("result").path("page").path("id").asText()), "create page: " + created);

            JsonNode app = invoke(NotionTool::handle, "tool.notion.page_write",
                    "{\"op\":\"append\",\"pageId\":\"pg-1\",\"content\":\"New line\"}");
            check(app.path("result").path("appendedBlocks").asInt() == 1, "append blocks: " + app);
        } finally {
            ApiClient.secretLookup = oldLookup;
            ApiClient.transport = oldTransport;
            NotionTool.config = oldConfig;
        }
    }

    static void pdfTests() throws Exception {
        var oldLookup = ApiClient.secretLookup;
        var oldConfig = PdfTool.config;
        String prefix = "_test-pdf-" + System.currentTimeMillis();
        Path samplePdf = Workspace.ROOT.resolve(prefix + "-src.pdf");
        Path emptyScanPdf = Workspace.ROOT.resolve(prefix + "-scan.pdf");
        Path mergedPdf = Workspace.ROOT.resolve(prefix + "-merged.pdf");
        Path splitPdf = Workspace.ROOT.resolve(prefix + "-split.pdf");
        Path stampedPdf = Workspace.ROOT.resolve(prefix + "-stamped.pdf");
        Path signedPdf = Workspace.ROOT.resolve(prefix + "-signed.pdf");
        Path tamperedPdf = Workspace.ROOT.resolve(prefix + "-tampered.pdf");
        Path pagesDir = Workspace.ROOT.resolve(prefix + "-pages");
        Files.createDirectories(Workspace.ROOT);
        try {
            PdfTool.config = PluginConfig.load(TOOLS.resolve("tool-pdf/plugin.json").toString());

            try (PDDocument doc = new PDDocument()) {
                for (int i = 1; i <= 2; i++) {
                    PDPage pg = new PDPage();
                    doc.addPage(pg);
                    try (PDPageContentStream cs = new PDPageContentStream(doc, pg)) {
                        cs.beginText();
                        cs.setFont(new PDType1Font(Standard14Fonts.FontName.HELVETICA), 12);
                        cs.newLineAtOffset(50, 700);
                        cs.showText("Invoice #" + i + " Total USD 199.50");
                        cs.endText();
                    }
                }
                doc.save(samplePdf.toFile());
            }
            try (PDDocument empty = new PDDocument()) {
                empty.addPage(new PDPage());
                empty.save(emptyScanPdf.toFile());
            }

            JsonNode esc = invoke(PdfTool::handle, "tool.pdf.inspect", "{\"file\":\"../escape.pdf\"}");
            check("capability.error".equals(esc.path("type").asText()), "escape rejected: " + esc);

            JsonNode insp = invoke(PdfTool::handle, "tool.pdf.inspect", "{\"file\":\"" + samplePdf.getFileName() + "\"}");
            check(insp.path("result").path("pages").asInt() == 2, "pages=2: " + insp);

            JsonNode ext = invoke(PdfTool::handle, "tool.pdf.extract", "{\"op\":\"text\",\"file\":\"" + samplePdf.getFileName() + "\"}");
            check(ext.path("result").path("text").asText().contains("Invoice #1") && !ext.path("result").path("looksScanned").asBoolean(true), "text extract: " + ext);

            JsonNode scanExt = invoke(PdfTool::handle, "tool.pdf.extract", "{\"op\":\"text\",\"file\":\"" + emptyScanPdf.getFileName() + "\"}");
            check(scanExt.path("result").path("looksScanned").asBoolean(false), "looksScanned hint: " + scanExt);

            JsonNode pngs = invoke(PdfTool::handle, "tool.pdf.extract",
                    "{\"op\":\"render_pages\",\"file\":\"" + samplePdf.getFileName() + "\",\"startPage\":1,\"endPage\":1,\"outputDir\":\"" + pagesDir.getFileName() + "\"}");
            check(pngs.path("result").path("renderedCount").asInt() == 1 && Files.isRegularFile(pagesDir.resolve("page-1.png")), "rendered PNG: " + pngs);

            JsonNode merged = invoke(PdfTool::handle, "tool.pdf.edit",
                    "{\"op\":\"merge\",\"files\":[\"" + samplePdf.getFileName() + "\",\"" + emptyScanPdf.getFileName() + "\"],\"output\":\"" + mergedPdf.getFileName() + "\"}");
            check(merged.path("result").path("mergedCount").asInt() == 2 && Files.isRegularFile(mergedPdf), "merge: " + merged);

            JsonNode split = invoke(PdfTool::handle, "tool.pdf.edit",
                    "{\"op\":\"split\",\"file\":\"" + mergedPdf.getFileName() + "\",\"startPage\":2,\"endPage\":2,\"output\":\"" + splitPdf.getFileName() + "\"}");
            check(split.path("result").path("pages").asInt() == 1 && Files.isRegularFile(splitPdf), "split: " + split);

            JsonNode stamped = invoke(PdfTool::handle, "tool.pdf.edit",
                    "{\"op\":\"stamp\",\"file\":\"" + splitPdf.getFileName() + "\",\"stampText\":\"VERIFIED\",\"output\":\"" + stampedPdf.getFileName() + "\"}");
            check(stamped.path("result").path("stampedPages").asInt() == 1, "stamp: " + stamped);

            // Real PKCS#12 PAdES signing + verify + tamper test
            byte[] p12Bytes = testPkcs12("testpass".toCharArray());
            String p12B64 = Base64.getEncoder().encodeToString(p12Bytes);
            ApiClient.secretLookup = (k, s) -> switch (k) {
                case "PDF_KEYSTORE_B64" -> p12B64;
                case "PDF_KEYSTORE_PASSWORD" -> "testpass";
                default -> null;
            };

            JsonNode signed = invoke(PdfTool::handle, "tool.pdf.sign",
                    "{\"op\":\"sign\",\"file\":\"" + samplePdf.getFileName() + "\",\"output\":\"" + signedPdf.getFileName() + "\",\"reason\":\"Audit Sign\"}");
            check("ETSI.CAdES.detached".equals(signed.path("result").path("subFilter").asText()), "PAdES subFilter: " + signed);

            JsonNode ver = invoke(PdfTool::handle, "tool.pdf.sign",
                    "{\"op\":\"verify\",\"file\":\"" + signedPdf.getFileName() + "\"}");
            check(ver.path("result").path("allCryptographicallyIntact").asBoolean(false), "PAdES signature intact: " + ver);

            byte[] rawSigned = Files.readAllBytes(signedPdf);
            rawSigned[11] ^= 0x01; // flip binary comment byte inside ByteRange[0] while keeping PDF valid
            Files.write(tamperedPdf, rawSigned);
            JsonNode tampered = invoke(PdfTool::handle, "tool.pdf.sign",
                    "{\"op\":\"verify\",\"file\":\"" + tamperedPdf.getFileName() + "\"}");
            check(!tampered.path("result").path("allCryptographicallyIntact").asBoolean(true)
                    && !tampered.path("result").path("signatures").get(0).path("intact").asBoolean(true),
                    "tampered PDF failed signature check: " + tampered);
        } finally {
            ApiClient.secretLookup = oldLookup;
            PdfTool.config = oldConfig;
            for (Path p : List.of(samplePdf, emptyScanPdf, mergedPdf, splitPdf, stampedPdf, signedPdf, tamperedPdf)) Files.deleteIfExists(p);
            RegistryClient.deleteTree(pagesDir);
        }
    }

    static byte[] testPkcs12(char[] password) throws Exception {
        KeyPairGenerator kpg = KeyPairGenerator.getInstance("RSA");
        kpg.initialize(2048);
        KeyPair kp = kpg.generateKeyPair();
        X500Name owner = new X500Name("CN=Kiwi Test Signer, O=MK8");
        var now = new java.util.Date();
        var end = new java.util.Date(now.getTime() + 86_400_000L * 30);
        var builder = new JcaX509v3CertificateBuilder(owner, BigInteger.ONE, now, end, owner, kp.getPublic());
        var signer = new JcaContentSignerBuilder("SHA256withRSA").build(kp.getPrivate());
        X509Certificate cert = new JcaX509CertificateConverter().getCertificate(builder.build(signer));
        KeyStore ks = KeyStore.getInstance("PKCS12");
        ks.load(null, password);
        ks.setKeyEntry("test", kp.getPrivate(), password, new Certificate[]{cert});
        var bout = new ByteArrayOutputStream();
        ks.store(bout, password);
        return bout.toByteArray();
    }

    static void visionTests() throws Exception {
        var oldLookup = ApiClient.secretLookup;
        var oldTransport = ApiClient.transport;
        var oldHook = VisionTool.http;
        var oldConfig = VisionTool.config;
        Path img1 = Workspace.ROOT.resolve("_test-vis-1.png");
        Path img2 = Workspace.ROOT.resolve("_test-vis-2.jpg");
        Files.createDirectories(Workspace.ROOT);
        try {
            VisionTool.config = PluginConfig.load(TOOLS.resolve("tool-vision/plugin.json").toString());
            VisionTool.http = null;
            Files.writeString(img1, "fake-png-bytes", StandardCharsets.UTF_8);
            Files.writeString(img2, "fake-jpg-bytes", StandardCharsets.UTF_8);

            ApiClient.secretLookup = (k, s) -> "OPENROUTER_API_KEY".equals(k) ? "or-tok-123" : null;
            ApiClient.transport = (method, uri, headers, body, timeout, maxBytes) -> {
                check("Bearer or-tok-123".equals(headers.get("Authorization")), "Vision bearer auth");
                JsonNode req = KernelEvent.MAPPER.readTree(new String(body, StandardCharsets.UTF_8));
                JsonNode content = req.path("messages").get(0).path("content");
                if (content.size() == 3) {
                    return okJson("{\"choices\":[{\"message\":{\"content\":\"```json\\n{\\\"vendor\\\":\\\"Acme\\\",\\\"total\\\":42.5}\\n```\"}}],\"usage\":{\"cost\":0.001}}");
                }
                return okJson("{\"choices\":[{\"message\":{\"content\":\"A coffee cup.\"}}]}");
            };

            JsonNode desc = invoke(VisionTool::handle, "tool.vision.describe", "{\"file\":\"" + img1.getFileName() + "\"}");
            check("A coffee cup.".equals(desc.path("result").asText()), "legacy string describe: " + desc);

            JsonNode ext = invoke(VisionTool::handle, "tool.vision.extract",
                    "{\"files\":[\"" + img1.getFileName() + "\",\"" + img2.getFileName() + "\"],\"prompt\":\"extract invoice\",\"schemaJson\":\"{vendor,total}\"}");
            check(ext.path("result").path("filesProcessed").asInt() == 2, "multi-image count: " + ext);
            check("Acme".equals(ext.path("result").path("data").path("vendor").asText()), "structured JSON parsed: " + ext);
        } finally {
            ApiClient.secretLookup = oldLookup;
            ApiClient.transport = oldTransport;
            VisionTool.http = oldHook;
            VisionTool.config = oldConfig;
            Files.deleteIfExists(img1);
            Files.deleteIfExists(img2);
        }
    }

    static void renderTests() throws Exception {
        var oldConfig = RenderTool.config;
        try {
            RenderTool.config = PluginConfig.load(TOOLS.resolve("tool-render/plugin.json").toString());
            RenderTool.REQUEST.set(KernelEvent.MAPPER.createObjectNode());

            JsonNode pdfIn = KernelEvent.MAPPER.readTree(
                    "{\"content\":\"# Report\\n\\n| a | b |\\n|---|---|\\n| 1 | 2 |\",\"kind\":\"markdown\",\"format\":\"pdf\",\"output\":\"_test_rep.pdf\",\"pageFormat\":\"Letter\",\"landscape\":true,\"marginMm\":20,\"headerFooter\":true}");
            RenderTool.Job job = RenderTool.job(pdfIn, null);
            check("pdf".equals(job.format()) && "_test_rep.pdf".equals(job.outputRel()), "job output: " + job);
            var po = RenderTool.CURRENT_PDF_OPTS.get();
            check(po != null && "Letter".equals(po.pageFormat()) && po.landscape() && po.marginMm() == 20 && po.headerFooter(), "PdfOpts: " + po);

            String mdHtml = RenderTool.page("markdown", "# Hi");
            check(mdHtml.contains("@media print") && mdHtml.contains("break-inside:avoid"), "print pagination CSS present");

            expect(SecurityException.class, () -> RenderTool.inWorkspace("../escape.pdf"), "escape blocked");
        } finally {
            RenderTool.REQUEST.remove();
            RenderTool.CURRENT_PDF_OPTS.remove();
            RenderTool.config = oldConfig;
        }
    }

    static Connection fakeConnection(List<String> recordedSql) {
        Statement st = (Statement) Proxy.newProxyInstance(NativeToolsTests.class.getClassLoader(), new Class<?>[]{Statement.class},
                (p, m, a) -> {
                    if ("execute".equals(m.getName()) && a != null && a.length == 1) { recordedSql.add(String.valueOf(a[0])); return false; }
                    if ("close".equals(m.getName())) return null;
                    return defaultVal(m.getReturnType());
                });
        ResultSetMetaData md = (ResultSetMetaData) Proxy.newProxyInstance(NativeToolsTests.class.getClassLoader(), new Class<?>[]{ResultSetMetaData.class},
                (p, m, a) -> switch (m.getName()) {
                    case "getColumnCount" -> 2;
                    case "getColumnLabel" -> ((Integer) a[0]) == 1 ? "id" : "name";
                    default -> defaultVal(m.getReturnType());
                });
        int[] rowIdx = {0};
        ResultSet rs = (ResultSet) Proxy.newProxyInstance(NativeToolsTests.class.getClassLoader(), new Class<?>[]{ResultSet.class},
                (p, m, a) -> switch (m.getName()) {
                    case "getMetaData" -> md;
                    case "next" -> (++rowIdx[0]) == 1;
                    case "getObject" -> ((Integer) a[0]) == 1 ? 7L : "sample";
                    case "close" -> null;
                    default -> defaultVal(m.getReturnType());
                });
        PreparedStatement ps = (PreparedStatement) Proxy.newProxyInstance(NativeToolsTests.class.getClassLoader(), new Class<?>[]{PreparedStatement.class},
                (p, m, a) -> switch (m.getName()) {
                    case "executeQuery" -> rs;
                    case "execute" -> false;
                    case "getUpdateCount" -> 2;
                    case "close" -> null;
                    default -> defaultVal(m.getReturnType());
                });
        return (Connection) Proxy.newProxyInstance(NativeToolsTests.class.getClassLoader(), new Class<?>[]{Connection.class},
                (p, m, a) -> switch (m.getName()) {
                    case "createStatement" -> st;
                    case "prepareStatement" -> { recordedSql.add(String.valueOf(a[0])); yield ps; }
                    case "close", "commit", "rollback", "setAutoCommit", "setReadOnly" -> null;
                    default -> defaultVal(m.getReturnType());
                });
    }

    static Object defaultVal(Class<?> t) {
        if (t == boolean.class) return false;
        if (t == int.class) return 0;
        if (t == long.class) return 0L;
        if (t == double.class) return 0.0;
        return null;
    }

    static void packedSmokeGate(String name) {
        Path tool = TOOLS.resolve(name);
        Path packTmp = null;
        Path dest = TOOLS.resolve("_nt-" + name);
        try {
            Plugins.Local local = Plugins.find(APP, name);
            check(local != null, "Plugins.find missing " + name);
            packTmp = Files.createTempDirectory("nt-pack-" + name);
            RegistryTool.Pack pack = RegistryTool.pack(APP, local, packTmp);

            var cases = PluginInstallerTool.loadSuite(tool);
            check(!cases.isEmpty(), name + " regression.json is empty");
            JsonNode pj = pack.manifest();
            String javaFile = pj.path("launch").path("command").get(1).asText();

            PluginInstallerTool.deleteDirectory(dest);
            PluginInstallerTool.copyDir(pack.dir(), dest);
            PluginInstallerTool.prebuild(dest, javaFile, null);
            String summary = PluginInstallerTool.smokeGate(ROOT, dest, pj, null, cases, cases.size(), null);
            pass("packed smoke gate: " + name + " — " + summary);
        } catch (Throwable t) {
            String why = String.valueOf(t.getMessage());
            if (NETWORK.matcher(why).find()) {
                skipped++;
                System.out.println("  SKIP  packed smoke gate: " + name + " (network: " + why + ")");
            } else {
                failed++;
                System.out.println("  FAIL  packed smoke gate: " + name + " -> " + why);
            }
        } finally {
            if (packTmp != null) try { RegistryClient.deleteTree(packTmp); } catch (Exception ignored) {}
            for (int i = 0; i < 20 && Files.exists(dest); i++) {
                try { PluginInstallerTool.deleteDirectory(dest); } catch (Exception ignored) {}
                if (Files.exists(dest)) try { Thread.sleep(250); } catch (InterruptedException e) { break; }
            }
        }
    }

    @FunctionalInterface interface Handler { void handle(String json, java.io.OutputStream out) throws Exception; }
    @FunctionalInterface interface Body { void run() throws Exception; }

    static JsonNode invoke(Handler h, String capability, String inputJson) throws Exception {
        String payload = "{\"name\":\"" + capability + "\",\"input\":" + inputJson + "}";
        String ev = KernelEvent.MAPPER.writeValueAsString(KernelEvent.withCorrelation(
                "capability." + capability, payload, "test", "corr-1", "console-local"));
        var out = new ByteArrayOutputStream();
        h.handle(ev, out);
        byte[] bytes = out.toByteArray();
        var bin = new java.io.ByteArrayInputStream(bytes);
        var root = KernelEvent.MAPPER.createObjectNode();
        var events = root.putArray("_events");
        for (String frame; (frame = KernelEvent.readFrame(bin)) != null; ) {
            KernelEvent resp = KernelEvent.MAPPER.readValue(frame, KernelEvent.class);
            events.add(resp.type());
            if ("capability.result".equals(resp.type()) || "capability.error".equals(resp.type())) {
                root.put("type", resp.type());
                JsonNode p = KernelEvent.MAPPER.readTree(resp.payload());
                if (p.has("result")) root.set("result", p.get("result"));
                if (p.has("reason")) root.put("reason", p.get("reason").asText());
                return root;
            }
        }
        return root;
    }

    static ApiClient.HttpResult okJson(String json) {
        return new ApiClient.HttpResult(200, Map.of("Content-Type", List.of("application/json")), json.getBytes(StandardCharsets.UTF_8));
    }

    static void test(String name, Body b) {
        try { b.run(); pass(name); }
        catch (Throwable t) { failed++; System.out.println("  FAIL  " + name + " -> " + t.getMessage()); t.printStackTrace(System.out); }
    }

    static void expect(Class<? extends Throwable> type, Body b, String what) {
        try { b.run(); }
        catch (Throwable t) { if (type.isInstance(t)) return; throw new AssertionError(what + ": expected " + type.getSimpleName() + ", got " + t); }
        throw new AssertionError(what + ": expected " + type.getSimpleName() + ", nothing thrown");
    }

    static void check(boolean ok, String why) { if (!ok) throw new AssertionError(why); }
    static void pass(String what) { passed++; System.out.println("  PASS  " + what); }
}
